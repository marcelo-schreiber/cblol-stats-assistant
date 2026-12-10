package com.cblolz.query;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assumptions.assumeThat;

import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

class ProcessCredentialsTest {

  @Test
  void readsUserCapabilitiesAndNoNewPrivsFromProcStatus() {
    ProcessCredentials worker =
        ProcessCredentials.parse(
            List.of(
                "Name:\tjava",
                "Uid:\t10001\t10001\t10001\t10001",
                "CapInh:\t0000000000000000",
                "CapPrm:\t0000000000000000",
                "CapEff:\t0000000000000000",
                "CapBnd:\t00000000a80425fb",
                "CapAmb:\t0000000000000000",
                "NoNewPrivs:\t1",
                "Seccomp:\t2"));

    assertThat(worker).isEqualTo(new ProcessCredentials(10001, false, true, true));
  }

  @Test
  void mixedIdsCapabilitiesAndGarbage() {
    // A saved uid that differs: the process could switch back to it.
    assertThat(ProcessCredentials.parse(List.of("Uid:\t10001\t10001\t0\t10001")).uid())
        .isEqualTo(-1);
    assertThat(ProcessCredentials.parse(List.of("CapEff:\t0000000000000020")).privileged())
        .isTrue();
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
    assertThat(ProcessEnvironment.describe())
        .contains("kernel=", "CapEff=", "Seccomp=", "lsm=", "nonDumpable=false", "cds=");
    assertThat(ProcessEnvironment.classDataArchives()).doesNotContain("?");
  }
}
