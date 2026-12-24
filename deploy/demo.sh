#!/bin/bash
# Runs the public demo on its own server: demo {install <host>|status|on|off|reset|update <commit>}. See README.md.
set -euo pipefail

here=$(dirname "$(readlink -f "$0")")
data=/var/lib/kaipay-demo
state=$data/state # The files open, planned and off. nginx reads the first two.
settings=$data/settings
limit=80 # per cent of the disk

say() { echo "$(date '+%F %T') $*"; }
stop_with() { say "$*" >&2; exit 1; }

setting() { sed -n "s/^$1=//p" "$settings"; }
load() {
  [ -f "$settings" ] || stop_with "Not installed: run 'demo.sh install' first"
  KAIPAY_DEMO_HOST=$(setting KAIPAY_DEMO_HOST); KAIPAY_VERSION=$(setting KAIPAY_VERSION)
  export KAIPAY_DEMO_HOST KAIPAY_VERSION
}
compose() { docker compose -f "$here/compose.yaml" --profile tunnel "$@"; }
# Without a token there is no tunnel, so nobody can reach the demo. That is how a rehearsal runs.
tunnel() { [ -s "$data/secrets/tunnel-token" ]; }
switched_off() { [ -f "$state/off" ]; }

alone() { # Two of these at once would undo each other's work.
  exec 9> "$data/lock"
  flock -w 600 9 || stop_with "Another command is still running"
  # The one before may have changed the version.
  [ ! -f "$settings" ] || load
}
close() { rm -f "$state/open" "$state/planned"; }
delete_all() { compose down --volumes; }

# The fullest of the disks that hold the data and Docker. Usually it is one.
disk_used() { df --output=pcent "$data" /var/lib/docker /var/lib/containerd | tr -dc '0-9\n' | sort -n | tail -1; }
disk_full() { [ "$(disk_used)" -ge "$limit" ]; }

# Only kaipay-demo-reset.service calls this. However it ends, the service calls ended().
reset() {
  if switched_off; then say "The demo is switched off, so nothing was started"; return; fi
  say "Reset: closing"
  rm -f "$state/open"
  # Until ended() removes this file, the uptime check gets no alarm.
  touch "$state/planned"
  # An update that was interrupted has left the files of another version here.
  git -C "$here" checkout --quiet --detach "$KAIPAY_VERSION"
  compose up -d --no-build --no-deps web $(tunnel && echo tunnel)
  # With the containers go their logs, with the volumes every payment.
  compose rm --stop --force --volumes kaipay kafka postgres
  docker volume rm --force kaipay-public-demo_postgres kaipay-public-demo_kafka > /dev/null
  docker builder prune --force > /dev/null || true
  disk_full && stop_with "Reset: the disk is still more than $limit% full, so the demo stays closed"
  say "Reset: starting with empty volumes"
  compose up -d --no-build --wait --wait-timeout 420 kaipay
  compose exec -T -e "ORIGIN=https://$KAIPAY_DEMO_HOST" web sh /test-visitor.sh
  touch "$state/open"
  rm -f "$state/planned"
  say "Reset: open"
}
ended() {
  if switched_off; then close; delete_all; elif [ ! -f "$state/open" ]; then close; fi
}
run_reset() { # As a service, a reset goes on if the connection to the server breaks.
  systemctl start kaipay-demo-reset || true
  if switched_off; then say "Switched off. 'demo on' opens it"; return; fi
  if [ -f "$state/open" ]; then say "Open"; return; fi
  journalctl -u kaipay-demo-reset -n 20 -o cat --no-pager
  say "The demo is CLOSED, because the reset failed"
  return 1
}

update() {
  local version=$1 before=$KAIPAY_VERSION failed=
  [[ $version =~ ^[0-9a-f]{40}$ ]] || stop_with "Give the whole commit ID, 40 characters"
  git -C "$here" fetch --quiet origin master
  git -C "$here" merge-base --is-ancestor "$version" origin/master || stop_with "This commit is not on master"
  git -C "$here" cat-file -e "$version:deploy/demo.sh" || stop_with "This commit is older than these server files"
  say "Update: from $before. Closing for some minutes, because the build needs the memory."
  close
  delete_all
  if git -C "$here" checkout --quiet --detach "$version" && build "$version"; then
    "$here/demo.sh" _units
  else
    failed=1
    say "Update: the build failed, going back"
    git -C "$here" checkout --quiet --detach "$before"
    KAIPAY_VERSION=$before
  fi
  flock -u 9 # The reset needs the lock.
  if ! run_reset; then
    [ "$before" != "$KAIPAY_VERSION" ] || stop_with "To go back, update to an older commit"
    stop_with "To go back: demo update $before"
  fi
  alone # Another update can have come in between.
  tidy "$before"
  [ -z "$failed" ] || stop_with "The build or a download failed. The demo has the version $KAIPAY_VERSION"
  [ "$KAIPAY_VERSION" = "$version" ] || stop_with "The demo has the version $KAIPAY_VERSION, because another update came later"
  say "The demo has the version $version"
}
build() { # build <commit>: the images are named after it, and the settings change only if both are there
  # Going back needs no build, so it brings back exactly what ran. The present version is built again, for renewed base images.
  if [ "$1" = "$KAIPAY_VERSION" ] || ! docker image inspect kaipay-public-demo-{app,web}:"$1" > /dev/null 2>&1; then
    KAIPAY_VERSION=$1 compose build --pull kaipay web || return
  fi
  KAIPAY_VERSION=$1 compose pull --quiet postgres kafka $(tunnel && echo tunnel) || return
  sed -i "s/^KAIPAY_VERSION=.*/KAIPAY_VERSION=$1/" "$settings" || return
  KAIPAY_VERSION=$1
}
tidy() { # tidy <commit>: only the images of this version and of the present one stay
  # Only a matter of space, so a failure here stops nothing. The check of the disk would notice.
  docker images --format '{{.Repository}}:{{.Tag}}' | grep -vxF "$(compose config --images)" | grep -v ":$1$" | xargs -r docker rmi > /dev/null || true
  docker image prune --force > /dev/null || true
}

install() {
  [ "$(id -u)" = 0 ] || stop_with "Run it with sudo"
  local host=${1:?demo.sh install <host name>}
  [[ $host =~ ^[a-z0-9.-]+$ ]] || stop_with "Give only the host name, for example demo.example.com"
  apt-get update -q
  apt-get install -y -q docker.io docker-compose-v2 docker-buildx git ufw unattended-upgrades
  timedatectl set-timezone Asia/Kuala_Lumpur
  # Only SSH from outside. No container publishes a port.
  ufw default deny incoming
  ufw allow OpenSSH
  ufw --force enable
  # Security updates by themselves. A restart they need comes before the nightly reset at 05:00.
  cat > /etc/apt/apt.conf.d/52kaipay-demo <<'APT'
APT::Periodic::Update-Package-Lists "1";
APT::Periodic::Unattended-Upgrade "1";
Unattended-Upgrade::Automatic-Reboot "true";
Unattended-Upgrade::Automatic-Reboot-Time "04:45";
APT
  mkdir -p "$state" "$data/secrets"
  alone
  # Closed until somebody switches it on.
  touch "$state/off"
  # The containers read single files as other users; on the server itself, only root gets into the folder.
  chmod 700 "$data/secrets"
  for name in DB_PASSWORD DB_ADMIN_PASSWORD; do
    [ -s "$data/secrets/$name" ] || head -c 32 /dev/urandom | sha256sum | cut -c1-64 | tr -d '\n' > "$data/secrets/$name"
  done
  touch "$data/secrets/tunnel-token"
  chmod 444 "$data/secrets"/*
  local version; version=$(git -C "$here" rev-parse HEAD)
  printf 'KAIPAY_DEMO_HOST=%s\nKAIPAY_VERSION=%s\n' "$host" "$version" > "$settings"
  ln -sf "$here/demo.sh" /usr/local/sbin/demo
  load
  # From an earlier installation
  close
  delete_all
  build "$version" || stop_with "The build failed"
  units
  say "Installed and switched off. Next: the tunnel token, then 'demo on'. See README.md."
}
units() {
  cp "$here"/systemd/*.service "$here"/systemd/*.timer /etc/systemd/system/
  systemctl daemon-reload
  systemctl enable --quiet kaipay-demo-reset.service
  systemctl enable --quiet --now kaipay-demo-reset.timer kaipay-demo-disk.timer
}

status() {
  if switched_off; then echo "Switched off"; elif [ -f "$state/open" ]; then echo "Open"
  elif [ -f "$state/planned" ]; then echo "Reset is running"
  else echo "CLOSED: during an update, after a full disk, or after a reset that failed (journalctl -u kaipay-demo-reset)"; fi
  echo "Version $KAIPAY_VERSION, disk $(disk_used)% used"
  compose ps --format 'table {{.Service}}\t{{.Status}}'
  free -m
}

main() {
  local command=${1:-status}
  [ $# = 0 ] || shift
  [ "$command" = install ] || load
  case $command in
    install) install "$@" ;;
    status) status ;;
    on) rm -f "$state/off"; run_reset ;;
    off) touch "$state/off"; close; systemctl stop kaipay-demo-reset; delete_all; say "Off, also after a restart, until 'demo on'" ;;
    reset) run_reset ;;
    update) alone; update "${1:?demo update <commit>}" ;;
    # For systemd
    _reset) alone; reset ;;
    _ended) ended ;;
    _check-disk) if [ -f "$state/open" ] && disk_full; then close; stop_with "The disk is $(disk_used)% full. Closed until the next reset"; fi ;;
    _units) units ;;
    *) stop_with "Use: demo {install <host>|status|on|off|reset|update <commit>}" ;;
  esac
}
# An update replaces this file while it runs. In one line, bash has read everything it needs before.
main "$@"; exit
