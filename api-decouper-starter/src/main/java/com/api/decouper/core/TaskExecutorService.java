package com.api.decouper.core;

import com.api.decouper.api.*;
import com.api.decouper.autoconfigure.DecouperProperties;
import com.api.decouper.entity.*;
import com.api.decouper.observability.RuntimeSignals;
import com.api.decouper.repository.*;
import com.api.decouper.spi.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * Shared synchronous entry for MQ and scheduler workers. Infrastructure failures propagate for
 * redelivery.
 */
public class TaskExecutorService implements AutoCloseable {
  private final LocalTaskRepository repository;
  private final HandlerResolver resolver;
  private final DecouperProperties config;
  private final RuntimeSignals signals;
  private final Semaphore capacity;
  private final ScheduledExecutorService heartbeats;
  private final ThreadPoolExecutor syncWorkers;
  private final TaskResultApplier applier;
  private final AtomicBoolean closed = new AtomicBoolean();

  public TaskExecutorService(
      LocalTaskRepository r, HandlerResolver h, DecouperProperties p, RuntimeSignals s) {
    p.validate();
    repository = r;
    resolver = h;
    config = p;
    signals = s;
    capacity = new Semaphore(p.getConcurrency());
    applier = new TaskResultApplier(r);
    syncWorkers = new ThreadPoolExecutor(
        p.getConcurrency(), p.getConcurrency(), 30, TimeUnit.SECONDS,
        new SynchronousQueue<>(), TaskExecutorService::syncThread);
    syncWorkers.allowCoreThreadTimeOut(true);
    heartbeats =
        Executors.newScheduledThreadPool(
            Math.min(2, p.getConcurrency()),
            run -> {
              Thread t = new Thread(run, "decouper-lease");
              t.setDaemon(true);
              return t;
            });
  }

  private static Thread syncThread(Runnable run) {
    Thread thread = new Thread(run, "decouper-sync");
    thread.setDaemon(true);
    return thread;
  }

  /** Timeout bounds caller waiting only. A started operation may still complete. */
  public <R> SyncResult<R> executeSync(SyncTicket ticket, long waitMillis, Class<R> type)
      throws InterruptedException, ExecutionException, TimeoutException {
    if (TransactionSynchronizationManager.isActualTransactionActive())
      throw new IllegalStateException("Commit the outer transaction first");
    if (waitMillis <= 0 || ticket == null || type == null)
      throw new IllegalArgumentException("Ticket, result type and positive timeout required");
    long start = System.nanoTime();
    long budget = TimeUnit.MILLISECONDS.toNanos(waitMillis);
    Future<SyncResult<R>> work = syncWorkers.submit(() -> deliver(ticket, type, start, budget));
    return work.get(Math.max(0, budget - (System.nanoTime() - start)), TimeUnit.NANOSECONDS);
  }

  private <R> SyncResult<R> deliver(SyncTicket ticket, Class<R> type, long start, long budget) {
    if (closed.get() || !capacity.tryAcquire()) throw new RejectedExecutionException("Busy");
    try {
      long id = ticket.getId();
      if (ticket.getOwner() != null && System.nanoTime() - start < budget) {
        LocalTask owned = repository.claimFirst(ticket, config.getLeaseMillis());
        if (owned != null) runOwned(id, owned, start, budget);
      }
      LocalTask task = repository.findById(id);
      if (task == null || !task.isSyncFirst()) throw new IllegalArgumentException("Invalid sync task");
      if (task.getStatus() == TaskStatus.SYNC_PENDING && repository.expirePending(id))
        task = repository.findById(id);
      if (task.getStatus() != TaskStatus.DONE)
        return new SyncResult<>(task.getStatus(), null, null);
      TaskHandler<?, ?> handler =
          resolver.resolve(task.getBizType(), task.getHandlerVersion(), task.context());
      Object value = handler.codec().decodeResult(task.getResultPayload(), task.getResultVersion());
      return new SyncResult<>(task.getStatus(), ExecutionResult.Kind.valueOf(task.getResultOutcome()),
          type.cast(value));
    } finally {
      capacity.release();
    }
  }

  public TaskTriggerResult executeTask(long taskId) {
    if (TransactionSynchronizationManager.isActualTransactionActive())
      throw new IllegalStateException("Trigger must run outside business transaction");
    if (closed.get() || !capacity.tryAcquire()) return TaskTriggerResult.BUSY;
    try {
      return run(taskId);
    } finally {
      capacity.release();
    }
  }

  private TaskTriggerResult run(long id) {
    LocalTask current = repository.findById(id);
    if (current == null) return TaskTriggerResult.NOT_FOUND;
    if (current.getStatus() == TaskStatus.DONE) return TaskTriggerResult.DONE;
    if (current.getStatus() == TaskStatus.SYNC_PENDING)
      return repository.expirePending(id) ? TaskTriggerResult.ADVANCED : TaskTriggerResult.SKIPPED;
    LocalTask owned = repository.claim(current, config.getLeaseMillis());
    if (owned == null) {
      signals.casMisses.incrementAndGet();
      return TaskTriggerResult.SKIPPED;
    }
    return runOwned(id, owned, 0, 0);
  }

  private TaskTriggerResult runOwned(long id, LocalTask owned, long start, long budget) {
    ScheduledFuture<?> heartbeat =
        heartbeats.scheduleWithFixedDelay(
            () -> {
              try {
                repository.renew(owned, config.getLeaseMillis());
              } catch (RuntimeException ignored) {
                /* Lease expiry is observable and recoverable. */
              }
            },
            config.getLeaseMillis() / 3,
            config.getLeaseMillis() / 3,
            TimeUnit.MILLISECONDS);
    try {
      if (exhausted(owned)) {
        repository.defer(owned, TaskStatus.MANUAL, repository.dbNow(), "BUDGET_EXHAUSTED");
        return TaskTriggerResult.ADVANCED;
      }
      TaskHandler<?, ?> handler;
      try {
        handler = resolver.resolve(owned.getBizType(), owned.getHandlerVersion(), owned.context());
      } catch (RuntimeException e) {
        repository.defer(owned, TaskStatus.MANUAL, repository.dbNow(), "ROUTE_UNAVAILABLE");
        return TaskTriggerResult.ADVANCED;
      }
      if (owned.getStatus() == TaskStatus.APPLYING) {
        apply(owned, handler);
        return state(id);
      }
      invoke(owned, handler, start, budget);
    } finally {
      heartbeat.cancel(false);
    }
    LocalTask result = repository.findById(id);
    if (result.getStatus() == TaskStatus.RESULT_READY) {
      LocalTask applying = repository.claim(result, config.getLeaseMillis());
      if (applying != null) return runOwned(id, applying, 0, 0);
    }
    return state(id);
  }

  private boolean exhausted(LocalTask t) {
    int max =
        t.getStatus() == TaskStatus.EXECUTING
            ? config.getMaxExecuteAttempts()
            : t.getStatus() == TaskStatus.RECOVERING
                ? config.getMaxRecoverAttempts()
                : config.getMaxApplyAttempts();
    return t.phaseAttempts() > max
        || (t.getStatus() == TaskStatus.EXECUTING
            && repository.dbNow().toEpochMilli() - t.getCreateTime()
                > config.getMaxTaskAgeMillis());
  }

  private <P, R> void invoke(LocalTask t, TaskHandler<P, R> h, long start, long budget) {
    P input;
    TaskCodec<P, R> codec;
    try {
      codec = h.codec();
      input = codec.decodeRequest(t.getPayload(), t.getPayloadVersion());
    } catch (RuntimeException ex) {
      repository.defer(t, TaskStatus.MANUAL, repository.dbNow(), "INPUT_CODEC_ERROR");
      return;
    }
    // Only the business invocation is caught. Persistence failures leave the lease for safe
    // recovery.
    ExecutionResult<R> result = null;
    RecoveryDecision<R> recovery = null;
    try {
      if (t.getStatus() == TaskStatus.EXECUTING) {
        if (budget > 0 && (!repository.canStartSync(t)
            || System.nanoTime() - start >= budget)) {
          repository.defer(t, TaskStatus.MANUAL, repository.dbNow(), "SYNC_NOT_STARTED");
          return;
        }
        result = h.execute(t.context(), input);
        if (result == null) throw new IllegalStateException("null execution result");
      } else {
        recovery = h.recover(t.context(), input);
        if (recovery == null) throw new IllegalStateException("null recovery decision");
      }
    } catch (Exception e) {
      repository.defer(
          t,
          TaskStatus.UNKNOWN,
          repository.dbNow().plusMillis(config.getRecoveryDelayMillis()),
          "BUSINESS_EXCEPTION");
      return;
    }
    if (recovery != null) {
      switch (recovery.getKind()) {
        case MANUAL:
          repository.defer(t, TaskStatus.MANUAL, repository.dbNow(), recovery.getReason());
          return;
        case WAIT:
          repository.defer(
              t, TaskStatus.UNKNOWN, recovery.getNextExecuteTime(), recovery.getReason());
          return;
        case RETRY:
          repository.defer(
              t, TaskStatus.RETRY_WAIT, recovery.getNextExecuteTime(), recovery.getReason());
          return;
        case RESULT:
          result = recovery.getResult();
          break;
        default:
          throw new IllegalStateException("Unsupported recovery decision");
      }
    }
    if (result.isConfirmed()) {
      String encoded;
      int resultVersion;
      try {
        encoded = codec.encodeResult(result.getValue());
        resultVersion = Checks.positive(codec.resultVersion(), "resultVersion");
        if (encoded != null && encoded.length() > 65535)
          throw new IllegalArgumentException("Result too large");
      } catch (RuntimeException e) {
        repository.defer(
            t,
            TaskStatus.UNKNOWN,
            repository.dbNow().plusMillis(config.getRecoveryDelayMillis()),
            "RESULT_CODEC_ERROR");
        return;
      }
      repository.saveResult(t, encoded, resultVersion, result.getKind(), result.getReason());
    } else if (result.getKind() == ExecutionResult.Kind.RETRY)
      repository.defer(t, TaskStatus.RETRY_WAIT, result.getNextExecuteTime(), result.getReason());
    else
      repository.defer(
          t,
          TaskStatus.UNKNOWN,
          repository.dbNow().plusMillis(config.getRecoveryDelayMillis()),
          result.getReason());
  }

  private void apply(LocalTask t, TaskHandler<?, ?> handler) {
    try {
      applier.apply(t, handler);
    } catch (RuntimeException e) {
      long base = config.getBackoffMillis();
      int shift = Math.min(20, Math.max(0, t.getApplyAttempts() - 1));
      long upper =
          Math.min(
              config.getMaxBackoffMillis(),
              base > (Long.MAX_VALUE >> shift) ? Long.MAX_VALUE : base << shift);
      long jitter = ThreadLocalRandom.current().nextLong(Math.max(1, upper / 4));
      repository.defer(
          t,
          TaskStatus.RESULT_READY,
          repository.dbNow().plusMillis(upper + Math.min(jitter, config.getMaxBackoffMillis() - upper)),
          "APPLY_FAILED");
    }
  }

  private TaskTriggerResult state(long id) {
    return repository.findById(id).getStatus() == TaskStatus.DONE
        ? TaskTriggerResult.DONE
        : TaskTriggerResult.ADVANCED;
  }

  public void close() {
    if (closed.compareAndSet(false, true)) {
      syncWorkers.shutdown();
      heartbeats.shutdownNow();
    }
  }
}
