package com.api.decouper.api;

import java.util.concurrent.CompletionStage;

/** Complete normally only on broker acknowledgement, exceptionally on send failure. */
@FunctionalInterface
public interface AsyncTaskMessagePublisher {
  CompletionStage<Void> publishAsync(long taskId) throws Exception;
}
