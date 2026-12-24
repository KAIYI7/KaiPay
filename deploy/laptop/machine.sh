#!/bin/bash
# Runs at every start of the machine, before its Docker.
set -euo pipefail

# A disk of a fixed size, so that the demo can never fill the computer's own. demo.sh closes the site when it is 80% full.
disk=/machine/disk
if [ ! -f "$disk" ]; then
  truncate -s 20G "$disk.new"
  mkfs.ext4 -q "$disk.new"
  mv "$disk.new" "$disk"
fi
# In a container, device files don't appear by themselves.
for n in {0..63}; do [ -b "/dev/loop$n" ] || mknod -m 660 "/dev/loop$n" b 7 "$n"; done
mkdir -p /disk
mountpoint -q /disk || mount -o loop,discard "$disk" /disk
for name in docker containerd kaipay-demo; do
  mkdir -p "/disk/$name" "/var/lib/$name"
  mountpoint -q "/var/lib/$name" || mount --bind "/disk/$name" "/var/lib/$name"
done
# After a crash, Docker can start the old containers again. The site stays closed until a reset has tested it.
rm -f /var/lib/kaipay-demo/state/{open,planned}

# This machine and its containers may reach the internet, but no private address: not the computer it runs on, not the home
# network. Names still work, because Docker Desktop answers for them at 127.0.0.11.
# Docker and ufw keep their own rules, and this table stays apart from both.
nft -f - <<'NFT'
table inet fence
delete table inet fence
table inet fence {
  chain outside {
    oifname { "lo", "docker0", "br-*" } accept
    meta nfproto ipv6 drop
    ip daddr { 0.0.0.0/8, 10.0.0.0/8, 100.64.0.0/10, 127.0.0.0/8, 169.254.0.0/16, 172.16.0.0/12, 192.168.0.0/16, 224.0.0.0/3 } drop
  }
  chain forward { type filter hook forward priority filter - 5; policy accept; jump outside; }
  chain output { type filter hook output priority filter - 5; policy accept; jump outside; }
}
NFT
