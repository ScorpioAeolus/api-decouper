package com.api.decouper.observability;

import java.util.concurrent.atomic.AtomicLong;

public final class RuntimeSignals {
  public final AtomicLong mqConfirmed = new AtomicLong();
  public final AtomicLong mqFailed = new AtomicLong();
  public final AtomicLong mqRejected = new AtomicLong();
  public final AtomicLong mqTimedOut = new AtomicLong();
  public final AtomicLong mqFailureSince = new AtomicLong();
  public final AtomicLong lastScanSuccess = new AtomicLong(System.currentTimeMillis());
  public final AtomicLong workerFailureSince = new AtomicLong();
  public final AtomicLong casMisses = new AtomicLong();

  public void mqFailure() {
    mqFailed.incrementAndGet();
    mqFailureSince.compareAndSet(0, System.currentTimeMillis());
  }

  public void mqSuccess() {
    mqConfirmed.incrementAndGet();
    mqFailureSince.set(0);
  }
}
