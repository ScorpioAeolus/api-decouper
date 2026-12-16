package com.api.decouper.api;

import com.api.decouper.entity.TaskStatus;
import lombok.Getter;
import lombok.RequiredArgsConstructor;

/** Outcome and value are available only after local application commits. */
@Getter
@RequiredArgsConstructor
public final class SyncResult<R> {
  private final TaskStatus status;
  private final ExecutionResult.Kind outcome;
  private final R value;
}
