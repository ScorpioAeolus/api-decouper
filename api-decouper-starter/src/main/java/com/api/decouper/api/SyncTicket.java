package com.api.decouper.api;

import lombok.Getter;

/** Keep inside the host. Never log or expose the first-call capability. */
@Getter
public final class SyncTicket {
  private final long id;
  private final String owner;

  public SyncTicket(long id, String owner) {
    this.id = id;
    this.owner = owner;
  }
}
