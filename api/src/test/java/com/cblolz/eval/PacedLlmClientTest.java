package com.cblolz.eval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.cblolz.analyst.AnalystException;
import com.cblolz.analyst.LlmClient.Message;
import com.cblolz.analyst.LlmClient.Mode;
import com.cblolz.eval.PacedLlmClient.Pacer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class PacedLlmClientTest {

  private final AtomicLong now = new AtomicLong(1_000);
  private final List<Long> sleeps = new ArrayList<>();

  private Pacer pacer() {
    return new Pacer(
        Duration.ofNanos(100),
        now::get,
        duration -> {
          sleeps.add(duration.toNanos());
          now.addAndGet(duration.toNanos());
        });
  }

  @Test
  void waitsOnlyWhenTheLastCallStartedLessThanAnIntervalAgo() {
    Pacer pacer = pacer();

    pacer.await();
    now.addAndGet(30);
    pacer.await();
    now.addAndGet(250);
    pacer.await();

    assertThat(sleeps).containsExactly(70L);
  }

  @Test
  void pacesEveryCallOfTheWrappedClient() {
    Pacer pacer = pacer();
    PacedLlmClient client = new PacedLlmClient(new EvalTestSupport.FakeLlm().refuse("P?"), pacer);
    List<Message> messages = List.of(Message.system("s"), Message.user("Pergunta: P?"));

    client.complete(messages, Mode.SQL);
    client.complete(messages, Mode.SQL);

    assertThat(sleeps).containsExactly(100L);
  }

  @Test
  void anInterruptedWaitEndsTheQuestion() {
    Pacer pacer =
        new Pacer(
            Duration.ofSeconds(1),
            now::get,
            duration -> {
              throw new InterruptedException();
            });
    pacer.await();

    assertThatThrownBy(pacer::await).isInstanceOf(AnalystException.class);
    assertThat(Thread.interrupted()).isTrue();
  }
}
