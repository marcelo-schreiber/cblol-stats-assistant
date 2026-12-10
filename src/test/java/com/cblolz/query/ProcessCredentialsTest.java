package com.cblolz.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assumptions.assumeThat;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.util.unit.DataSize;

class ProcessCredentialsTest {

  private static List<String> status(String uid, String capEff, String noNewPrivs) {
    return List.of(
        "Name:\tjava",
        "Uid:\t" + uid,
        "Gid:\t10002\t10002\t10002\t10002",
        "CapInh:\t0000000000000000",
        "CapPrm:\t" + capEff,
        "CapEff:\t" + capEff,
        "CapBnd:\t00000000a80425fb",
        "CapAmb:\t0000000000000000",
        "NoNewPrivs:\t" + noNewPrivs);
  }

  private static final ProcessCredentials APP = new ProcessCredentials(10001, false, false);

  @Test
  void aWorkerOfItsOwnUserWithNoCapabilityIsIsolated() {
    ProcessCredentials worker =
        ProcessCredentials.parse(status("10002\t10002\t10002\t10002", "0000000000000000", "1"));

    assertThat(worker).isEqualTo(new ProcessCredentials(10002, false, true));
    assertThat(worker.isolatedFrom(APP)).isTrue();
  }

  @Test
  void anythingLessIsNot() {
    // Same user as the app: could read its /proc/<pid>/environ.
    assertThat(
            ProcessCredentials.parse(status("10001\t10001\t10001\t10001", "0000000000000000", "1"))
                .isolatedFrom(APP))
        .isFalse();
    // Saved uid of the app: could switch back to it.
    ProcessCredentials mixed =
        ProcessCredentials.parse(status("10002\t10002\t10001\t10002", "0000000000000000", "1"));
    assertThat(mixed.uid()).isEqualTo(-1);
    assertThat(mixed.isolatedFrom(APP)).isFalse();
    // Holds a capability (CAP_KILL here).
    assertThat(
            ProcessCredentials.parse(status("10002\t10002\t10002\t10002", "0000000000000020", "1"))
                .isolatedFrom(APP))
        .isFalse();
    // Could gain privileges from a setuid program.
    assertThat(
            ProcessCredentials.parse(status("10002\t10002\t10002\t10002", "0000000000000000", "0"))
                .isolatedFrom(APP))
        .isFalse();
    assertThat(ProcessCredentials.UNKNOWN.isolatedFrom(APP)).isFalse();
    assertThat(new ProcessCredentials(10002, false, true).isolatedFrom(ProcessCredentials.UNKNOWN))
        .isFalse();
    assertThat(ProcessCredentials.parse(List.of("garbage", "Uid:\tx")))
        .isEqualTo(ProcessCredentials.UNKNOWN);
  }

  @Test
  void readsThisProcess() {
    assumeThat(Path.of("/proc/self/status")).exists();

    assertThat(ProcessCredentials.self().uid()).isNotNegative();
    // The test JVM runs a readable java binary: its /proc is open to its own user.
    assumeThat(ProcessCredentials.self().uid()).isPositive();
    assertThat(ProcessCredentials.selfNonDumpable()).isFalse();
  }

  @Test
  void theWorkerUserIsValidatedWithItsSetpriv() {
    DataSize cap = DataSize.ofMegabytes(256);
    DataSize heap = DataSize.ofMegabytes(64);
    Duration start = Duration.ofSeconds(30);
    Duration grace = Duration.ofSeconds(2);

    QueryProperties.Worker blank =
        new QueryProperties.Worker(cap, heap, start, grace, false, " ", null, false);
    assertThat(blank.runAsUser()).isNull();
    assertThat(blank.switchesUser()).isFalse();
    // Render cannot set an empty variable: "none" is the app's own user too.
    assertThat(
            new QueryProperties.Worker(cap, heap, start, grace, false, "none", null, true)
                .switchesUser())
        .isFalse();
    QueryProperties.Worker own =
        new QueryProperties.Worker(
            cap, heap, start, grace, false, "cblolz-worker", Path.of("/usr/bin/setpriv"), false);
    assertThat(own.switchesUser()).isTrue();
    assertThatThrownBy(() ->
            new QueryProperties.Worker(
                cap, heap, start, grace, false, "root;id", Path.of("/usr/bin/setpriv"), false))
        .hasMessageContaining("not a user name");
    assertThatThrownBy(() ->
            new QueryProperties.Worker(
                cap, heap, start, grace, false, "cblolz-worker", Path.of("setpriv"), false))
        .hasMessageContaining("absolute");
  }
}
