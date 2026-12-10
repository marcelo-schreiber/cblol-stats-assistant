# Restrições do container do Render (log "Process environment:" do app no Render, 2026-12-10),
# para os testes da imagem: iguais às de lá e, onde não dá para copiar com certeza, mais frouxas,
# nunca mais rígidas (uma defesa que só existisse aqui esconderia um ataque que lá funciona).
#
#   Render: CapBnd=0x400cb NoNewPrivs=1 Seccomp=0 lsm=cri-containerd.apparmor.d (enforce)
#
# - Bounding set: as mesmas 6 capabilities (CHOWN, DAC_OVERRIDE, FOWNER, SETGID, SETUID, SYS_CHROOT).
# - no_new_privs: igual (ligado).
# - Seccomp: igual (nenhum filtro).
# - AppArmor: o perfil do containerd do Render não está aqui; sem perfil nenhum é o lado mais frouxo.
# - Memória: igual (512 MB). CPU: sem limite por padrão (mais CPU faz mais trabalho em 5 s, o lado
#   mais frouxo); CHECK_CPUS=0.1 imita o Render free. Sem limite de PIDs e com o disco gravável,
#   como (até onde se sabe) lá.
#
# Uso: source scripts/render-like.sh; docker run "${RENDER_LIKE[@]}" ...
# shellcheck disable=SC2034
RENDER_LIKE=(
  --cap-drop ALL
  --cap-add CHOWN --cap-add DAC_OVERRIDE --cap-add FOWNER
  --cap-add SETGID --cap-add SETUID --cap-add SYS_CHROOT
  --security-opt no-new-privileges
  --security-opt seccomp=unconfined
  --security-opt apparmor=unconfined
)
# O CapBnd que o app tem de ver com essas opções (o mesmo do Render).
RENDER_CAP_BND=00000000000400cb
