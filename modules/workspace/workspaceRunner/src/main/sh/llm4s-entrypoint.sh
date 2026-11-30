#!/bin/sh
# The workspace-runner image's entry point (design §4.39, #2008, #870).
#
# A cgroup per command needs the container's cgroup v2 hierarchy writable, which Docker mounts read-only. When the
# container has a private cgroup namespace (its own cgroup reads as the root, "0::/") and was started with
# CAP_SYS_ADMIN and without AppArmor's docker-default profile (`--cgroupns=private --cap-add SYS_ADMIN
# --security-opt apparmor=unconfined`), the mount is made read-write here. Otherwise the remount fails, quietly, and
# the runner reports at startup that commands' daemons can outlive them.
#
# No egress (#870): with LLM4S_NO_EGRESS=1, which ContainerisedWorkspace sets when the sandbox allows no network, and
# CAP_NET_ADMIN (`--cap-add NET_ADMIN`), the container's firewall lets out only loopback and the replies to
# connections the container accepted (the runner's published port), for IPv4 and IPv6. Nothing in the container, the
# runner included, can then open a connection out. When the firewall cannot be set, the container does not start:
# the sandbox asked for no network, and a runner that started anyway would not give it.
#
# The runner never runs as root (#3064). The entry point starts as root, with only the capabilities it needs
# (ContainerisedWorkspace starts it `--cap-drop ALL --cap-add CHOWN --cap-add SETUID --cap-add SETGID --cap-add SETPCAP`,
# plus NET_ADMIN and SYS_ADMIN for the above), and then runs the runner as:
#   - LLM4S_RUNNER_UID / LLM4S_RUNNER_GID, when set;
#   - else the owner of /workspace, so on a Linux host the files commands make are the host user's;
#   - else, when /workspace is root's (a Docker Desktop mount shows every file as root's, and lets any user write),
#     uid and gid 1001.
# uid 0 is used only when LLM4S_RUNNER_UID says 0 (rootless Docker, whose container root is the host user). The runner's
# home and its private temporary directory are handed to that user (CHOWN), and with cgroups enabled, a child cgroup
# is delegated to the runner after moving the entry point and docker-init out of the root cgroup. Then every
# capability is dropped, from the effective, permitted, inheritable and bounding sets, as the user is switched (setpriv:
# SETUID, SETGID, SETPCAP): neither the runner nor any command it starts holds any capability, so neither can undo the
# firewall, and `no-new-privileges` keeps them from gaining one.
set -u
if [ "$(cat /proc/self/cgroup 2>/dev/null)" = "0::/" ] && grep -q ' /sys/fs/cgroup cgroup2 ro[ ,]' /proc/mounts; then
  mount -o remount,bind,rw /sys/fs/cgroup 2>/dev/null || true
fi

no_egress() {
  "$1" -w -A OUTPUT -o lo -j ACCEPT &&
    "$1" -w -A OUTPUT -m conntrack --ctstate ESTABLISHED,RELATED -j ACCEPT &&
    "$1" -w -P OUTPUT DROP
}

if [ "${LLM4S_NO_EGRESS:-}" = "1" ]; then
  if ! no_egress iptables; then
    echo "llm4s-entrypoint: LLM4S_NO_EGRESS=1, but the container's IPv4 egress could not be blocked; start it with" \
      "--cap-add NET_ADMIN, or allow the sandbox network (networkAllowed = true) (#870)" >&2
    exit 78
  fi
  # a container without IPv6 (no interface listed: procfs reports every file's size as 0, so it is read, not
  # tested with -s) has no IPv6 egress to block; one with it fails closed like IPv4
  if grep -q . /proc/net/if_inet6 2>/dev/null && ! no_egress ip6tables; then
    echo "llm4s-entrypoint: LLM4S_NO_EGRESS=1, but the container's IPv6 egress could not be blocked (#870)" >&2
    exit 78
  fi
  export LLM4S_EGRESS=blocked
fi

refuse() {
  echo "llm4s-entrypoint: $*" >&2
  exit 78
}

numeric() { case "$1" in '' | *[!0-9]*) return 1 ;; *) return 0 ;; esac }

uid="${LLM4S_RUNNER_UID:-}"
gid="${LLM4S_RUNNER_GID:-}"
if [ -z "$uid" ]; then
  uid=$(stat -c %u /workspace 2>/dev/null) || uid=0
  [ -n "$gid" ] || gid=$(stat -c %g /workspace 2>/dev/null) || gid=0
  if [ "$uid" = 0 ]; then
    uid=1001
    [ -n "${LLM4S_RUNNER_GID:-}" ] || gid=1001
  fi
fi
[ -n "$gid" ] || gid="$uid"
numeric "$uid" || refuse "LLM4S_RUNNER_UID '$uid' is not a numeric uid (#3064)"
numeric "$gid" || refuse "LLM4S_RUNNER_GID '$gid' is not a numeric gid (#3064)"

home=/home/llm4s-runner
# chmod while root still owns it: once handed over, changing its mode would need CAP_FOWNER
mkdir -p "$home" /var/tmp/llm4s-runner &&
  chmod 0700 "$home" /var/tmp/llm4s-runner &&
  chown "$uid:$gid" "$home" /var/tmp/llm4s-runner ||
  refuse "the runner's home and temporary directory could not be handed to uid $uid (start the container with" \
    "--cap-add CHOWN) (#3064)"

# cgroups per command: controllers need an empty parent cgroup. Move every process in the container root (including
# docker-init) to a runner-process leaf, then enable the controllers on its empty parent and delegate that parent.
if [ "$(cat /proc/self/cgroup 2>/dev/null)" = "0::/" ] && grep -q ' /sys/fs/cgroup cgroup2 rw[ ,]' /proc/mounts; then
  if [ "${LLM4S_COMMAND_CGROUPS:-}" = "1" ]; then
    root=/sys/fs/cgroup
    runner_cgroup="$root/llm4s-runner"
    if mkdir "$runner_cgroup" 2>/dev/null; then
      if mkdir "$runner_cgroup/process" 2>/dev/null; then
        moved=true
        while read -r pid; do
          [ -n "$pid" ] || continue
          if ! printf '%s\n' "$pid" > "$runner_cgroup/process/cgroup.procs" 2>/dev/null; then
            moved=false
            break
          fi
        done < "$root/cgroup.procs"
      else
        moved=false
      fi
      if [ "$moved" = true ]; then
        for controller in memory pids cpu; do
          if grep -qw "$controller" "$root/cgroup.controllers"; then
            printf '+%s\n' "$controller" > "$root/cgroup.subtree_control" 2>/dev/null ||
              echo "llm4s-entrypoint: could not enable cgroup controller $controller" >&2
          fi
        done
        for controller in memory pids cpu; do
          if grep -qw "$controller" "$runner_cgroup/cgroup.controllers"; then
            printf '+%s\n' "$controller" > "$runner_cgroup/cgroup.subtree_control" 2>/dev/null ||
              echo "llm4s-entrypoint: could not enable child cgroup controller $controller" >&2
          fi
        done
        chown "$uid:$gid" "$runner_cgroup" "$runner_cgroup/cgroup.procs" "$runner_cgroup/cgroup.subtree_control" \
          "$runner_cgroup/cgroup.threads" 2>/dev/null ||
          echo "llm4s-entrypoint: could not delegate $runner_cgroup to uid $uid" >&2
      else
        echo "llm4s-entrypoint: could not move every root process into $runner_cgroup; resource limits may be unavailable" >&2
      fi
    else
      echo "llm4s-entrypoint: could not create $runner_cgroup; per-command resource limits may be unavailable" >&2
    fi
  else
    chown "$uid:$gid" /sys/fs/cgroup /sys/fs/cgroup/cgroup.procs /sys/fs/cgroup/cgroup.threads \
      /sys/fs/cgroup/cgroup.subtree_control 2>/dev/null || true
  fi
fi

# the runner's JVM takes the same home (its user may have no passwd entry), which commands are granted read-write
export HOME="$home" USER=llm4s-runner LOGNAME=llm4s-runner JAVA_OPTS="${JAVA_OPTS:-} -Duser.home=$home"
exec setpriv --reuid="$uid" --regid="$gid" --clear-groups --inh-caps=-all --bounding-set=-all -- "$@" ||
  refuse "could not switch to uid $uid, gid $gid without capabilities (start the container with --cap-add SETUID" \
    "--cap-add SETGID --cap-add SETPCAP) (#3064)"
