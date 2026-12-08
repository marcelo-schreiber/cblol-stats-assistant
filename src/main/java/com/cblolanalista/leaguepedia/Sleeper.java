package com.cblolanalista.leaguepedia;

import java.time.Duration;

/** Blocks the calling thread. Abstracted so tests can check waits without really waiting. */
@FunctionalInterface
public interface Sleeper {

  void sleep(Duration duration) throws InterruptedException;

  static Sleeper system() {
    return Thread::sleep;
  }
}
