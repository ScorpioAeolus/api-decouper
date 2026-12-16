package com.api.decouper.core;

import com.api.decouper.api.AsyncTaskMessagePublisher;
import com.api.decouper.api.TaskMessagePublisher;
import com.api.decouper.autoconfigure.DecouperProperties;
import com.api.decouper.observability.RuntimeSignals;
import java.util.concurrent.*;

/** Best-effort wakeups. Never run a producer on the transaction or scanner thread. */
final class WakeupDispatcher implements AutoCloseable {
  private final ThreadPoolExecutor workers;
  private final ScheduledThreadPoolExecutor timer;
  private final RuntimeSignals signals;
  private final TaskMessagePublisher publisher;
  private final AsyncTaskMessagePublisher async;
  private final long timeoutMillis;

  WakeupDispatcher(TaskMessagePublisher publisher, AsyncTaskMessagePublisher async,
      RuntimeSignals signals, DecouperProperties options) {
    options.validate();
    this.signals = signals;
    this.publisher = publisher;
    this.async = async;
    timeoutMillis = options.getMqTimeoutMillis();
    int size = options.getMqWorkers();
    workers = new ThreadPoolExecutor(size, size, 30, TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(options.getMqQueueCapacity()), WakeupDispatcher::daemon);
    workers.allowCoreThreadTimeOut(true);
    timer = new ScheduledThreadPoolExecutor(1, WakeupDispatcher::daemon);
    timer.setRemoveOnCancelPolicy(true);
  }

  private static Thread daemon(Runnable run) {
    Thread thread = new Thread(run, "decouper-mq");
    thread.setDaemon(true);
    return thread;
  }

  void offer(long id) {
    try {
      workers.execute(() -> send(id));
    } catch (RejectedExecutionException rejected) {
      signals.mqRejected.incrementAndGet();
      signals.mqFailure();
    }
  }

  private void send(long id) {
    FutureTask<Void> attempt = new FutureTask<>(() -> publish(id));
    ScheduledFuture<?> timeout;
    try {
      timeout = timer.schedule(() -> expire(attempt), timeoutMillis, TimeUnit.MILLISECONDS);
    } catch (RejectedExecutionException closed) {
      signals.mqFailure();
      return;
    }
    try {
      attempt.run();
      attempt.get();
      signals.mqSuccess();
    } catch (CancellationException expired) {
      // The timer owns the timeout signal. Late acknowledgements cannot mark success.
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      signals.mqFailure();
    } catch (ExecutionException failed) {
      signals.mqFailure();
    } finally {
      timeout.cancel(false);
    }
  }

  private Void publish(long id) throws Exception {
    if (async != null) return async.publishAsync(id).toCompletableFuture().get();
    publisher.publish(id);
    return null;
  }

  private void expire(FutureTask<Void> attempt) {
    if (attempt.cancel(true)) {
      signals.mqTimedOut.incrementAndGet();
      signals.mqFailure();
    }
  }

  @Override
  public void close() {
    workers.shutdownNow();
    timer.shutdownNow();
  }
}
