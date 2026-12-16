package com.api.decouper.core;

import com.api.decouper.api.*;
import com.api.decouper.autoconfigure.DecouperProperties;
import com.api.decouper.observability.RuntimeSignals;
import com.api.decouper.repository.LocalTaskRepository;
import org.springframework.transaction.support.*;

public class TaskSubmissionService implements AutoCloseable {
  private final LocalTaskRepository repository;
  private final WakeupDispatcher dispatcher;

  public TaskSubmissionService(LocalTaskRepository r, TaskMessagePublisher p, RuntimeSignals s) {
    this(r, p, null, s, new DecouperProperties());
  }

  public TaskSubmissionService(LocalTaskRepository r, TaskMessagePublisher publisher,
      AsyncTaskMessagePublisher async, RuntimeSignals signals, DecouperProperties options) {
    repository = r;
    if (publisher != null && async != null)
      throw new IllegalArgumentException("Configure only one task publisher");
    dispatcher = publisher == null && async == null ? null
        : new WakeupDispatcher(publisher, async, signals, options);
  }

  public SyncTicket submitSync(TaskRequest request, long windowMillis) {
    return repository.mandatory(() -> repository.insertSync(request, windowMillis));
  }

  public long submit(TaskRequest request) {
    return repository.mandatory(() -> insertAndRegister(request));
  }

  private long insertAndRegister(TaskRequest request) {
    long id = repository.insert(request);
    if (dispatcher != null)
      TransactionSynchronizationManager.registerSynchronization(
          new TransactionSynchronization() {
            @Override
            public void afterCommit() {
              dispatcher.offer(id);
            }
          });
    return id;
  }

  @Override
  public void close() {
    if (dispatcher != null) dispatcher.close();
  }
}
