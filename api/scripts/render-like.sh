# Restrictions of the Render container (the app's "Process environment:" log on Render, 2026-12-10),
# for the image tests: the same as there and, where they cannot be copied for sure, looser, never
# stricter (a defense that only existed here would hide an attack that works there).
#
#   Render: CapBnd=0x400cb NoNewPrivs=1 Seccomp=0 lsm=cri-containerd.apparmor.d (enforce)
#
# - Bounding set: the same 6 capabilities (CHOWN, DAC_OVERRIDE, FOWNER, SETGID, SETUID, SYS_CHROOT).
# - no_new_privs: the same (on).
# - Seccomp: the same (no filter).
# - AppArmor: Render's containerd profile is not available here; no profile at all is the looser side.
# - Memory: the same (512 MB). CPU: no limit by default (more CPU does more work in 5 s, the looser
#   side); CHECK_CPUS=0.1 mimics Render free. No PID limit and a writable disk, as (as far as we
#   know) there.
#
# Usage: source scripts/render-like.sh; docker run "${RENDER_LIKE[@]}" ...
# shellcheck disable=SC2034
RENDER_LIKE=(
  --cap-drop ALL
  --cap-add CHOWN --cap-add DAC_OVERRIDE --cap-add FOWNER
  --cap-add SETGID --cap-add SETUID --cap-add SYS_CHROOT
  --security-opt no-new-privileges
  --security-opt seccomp=unconfined
  --security-opt apparmor=unconfined
)
# The CapBnd the app must see with these options (the same as Render's).
RENDER_CAP_BND=00000000000400cb
