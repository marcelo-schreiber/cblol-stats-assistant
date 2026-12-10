/*
 * cblolz-sandbox: runs a program under a seccomp filter, with no privilege at all (so it works on
 * Render, which gives the container no capabilities but no seccomp filter either).
 *
 *   cblolz-sandbox -- program [args...]
 *
 * The app starts the SQL worker through it. If a bug in DuckDB ever let a query run native code in
 * the worker, that code could still not:
 *   - open a socket (no network: not the API on localhost, not the internet, not Render's network);
 *   - create a process (threads still can): nothing outlives the worker;
 *   - signal any process but itself (the app, PID 1);
 *   - read or write another process's memory (ptrace, process_vm_*);
 *   - reach the kernel interfaces most used to escape a container (io_uring, bpf, userfaultfd,
 *     namespaces, mounts, keyrings, modules, perf events...).
 * Everything else is allowed: a filter that denies only what is dangerous cannot break the JVM on
 * a syscall nobody thought of. Denied calls fail with EPERM (clone3 with ENOSYS, so that glibc
 * falls back to clone, which is checked). Syscalls of another architecture (32-bit, x32) kill the
 * process: they would get around the filter.
 *
 * The filter stays on across execve and is inherited by every thread; nothing can remove it.
 */
#define _GNU_SOURCE
#include <errno.h>
#include <sched.h>
#include <seccomp.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/prctl.h>
#include <unistd.h>

static void fail(const char *what, int error) {
  fprintf(stderr, "cblolz-sandbox: %s: %s\n", what, strerror(error));
  exit(126);
}

static void rule(scmp_filter_ctx ctx, uint32_t action, const char *name, unsigned int count,
                 const struct scmp_arg_cmp *arg) {
  int nr = seccomp_syscall_resolve_name(name);
  if (nr == __NR_SCMP_ERROR) {
    return; /* not a syscall on this architecture */
  }
  int rc = count == 0 ? seccomp_rule_add(ctx, action, nr, 0)
                      : seccomp_rule_add_array(ctx, action, nr, count, arg);
  if (rc < 0) {
    fprintf(stderr, "cblolz-sandbox: rule for %s: %s\n", name, strerror(-rc));
    exit(126);
  }
}

static void deny(scmp_filter_ctx ctx, const char *name) {
  rule(ctx, SCMP_ACT_ERRNO(EPERM), name, 0, NULL);
}

static const char *const DENIED[] = {
    /* Network: no socket can be created (the worker talks to the app over its stdin/stdout). */
    "socket", "socketpair",
    /* Processes: no fork; clone is checked below. */
    "fork", "vfork",
    /* Other processes' memory, and signals through pidfds or to bare thread ids. */
    "ptrace", "process_vm_readv", "process_vm_writev", "kcmp", "pidfd_open", "pidfd_getfd",
    "pidfd_send_signal", "tkill",
    /* Kernel surface used to attack the kernel or escape the container. */
    "io_uring_setup", "io_uring_enter", "io_uring_register", "bpf", "userfaultfd",
    "perf_event_open", "unshare", "setns", "mount", "umount2", "pivot_root", "chroot",
    "open_tree", "move_mount", "fsopen", "fsconfig", "fsmount", "fspick", "mount_setattr",
    "name_to_handle_at", "open_by_handle_at", "keyctl", "add_key", "request_key",
    "init_module", "finit_module", "delete_module", "kexec_load", "kexec_file_load", "reboot",
    "swapon", "swapoff", "acct", "quotactl", "quotactl_fd", "syslog", "iopl", "ioperm",
    "modify_ldt", "uselib", "personality", "lookup_dcookie", "vhangup", "memfd_secret",
    "fanotify_init", "landlock_create_ruleset",
};

int main(int argc, char **argv) {
  if (argc < 3 || strcmp(argv[1], "--") != 0) {
    fprintf(stderr, "usage: cblolz-sandbox -- program [args...]\n");
    return 2;
  }
  /* execve keeps the pid: the program run below is this process. */
  const scmp_datum_t self = (scmp_datum_t)getpid();

  /* Needed to load a filter without CAP_SYS_ADMIN; also, nothing run from here gains privileges. */
  if (prctl(PR_SET_NO_NEW_PRIVS, 1, 0, 0, 0) != 0) {
    fail("no_new_privs", errno);
  }
  scmp_filter_ctx ctx = seccomp_init(SCMP_ACT_ALLOW);
  if (ctx == NULL) {
    fail("seccomp_init", ENOMEM);
  }
  /* Other architectures' syscalls would bypass the rules below. */
  if (seccomp_attr_set(ctx, SCMP_FLTATR_ACT_BADARCH, SCMP_ACT_KILL_PROCESS) < 0) {
    fail("bad-arch action", EINVAL);
  }

  for (size_t i = 0; i < sizeof DENIED / sizeof DENIED[0]; i++) {
    deny(ctx, DENIED[i]);
  }

  /* clone: threads only (CLONE_THREAD); a new process is refused. */
  struct scmp_arg_cmp no_thread = SCMP_A0(SCMP_CMP_MASKED_EQ, CLONE_THREAD, 0);
  rule(ctx, SCMP_ACT_ERRNO(EPERM), "clone", 1, &no_thread);
  /* clone3 passes its flags in memory, out of the filter's reach: glibc falls back to clone. */
  rule(ctx, SCMP_ACT_ERRNO(ENOSYS), "clone3", 0, NULL);

  /* Signals only to this process (the JVM signals its own threads with tgkill(self, ...)). */
  struct scmp_arg_cmp other = SCMP_A0(SCMP_CMP_NE, self);
  rule(ctx, SCMP_ACT_ERRNO(EPERM), "kill", 1, &other);
  rule(ctx, SCMP_ACT_ERRNO(EPERM), "tgkill", 1, &other);
  rule(ctx, SCMP_ACT_ERRNO(EPERM), "rt_sigqueueinfo", 1, &other);
  rule(ctx, SCMP_ACT_ERRNO(EPERM), "rt_tgsigqueueinfo", 1, &other);

  int rc = seccomp_load(ctx);
  if (rc < 0) {
    fail("seccomp_load", -rc);
  }
  seccomp_release(ctx);

  /* PATH lookup (the worker passes an absolute path; with no PATH, glibc tries /bin:/usr/bin). */
  execvp(argv[2], argv + 2);
  fail(argv[2], errno);
  return 126;
}
