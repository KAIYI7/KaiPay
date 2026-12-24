# A machine of its own for the demo, inside Docker Desktop: Ubuntu 24.04 with systemd. demo.sh installs its own Docker in it,
# as on a rented server. See "On your own computer" in ../README.md.
FROM ubuntu:24.04
RUN apt-get update -q \
  && DEBIAN_FRONTEND=noninteractive apt-get install -y -q systemd systemd-sysv dbus sudo ca-certificates git iproute2 iptables nftables procps e2fsprogs tzdata \
  && rm -f /usr/sbin/policy-rc.d \
  && systemctl mask systemd-resolved systemd-networkd getty.target console-getty.service
# These would change the kernel, devices and settings that all containers of the computer share.
RUN systemctl mask systemd-sysctl.service systemd-modules-load.service systemd-binfmt.service proc-sys-fs-binfmt_misc.automount \
  systemd-udevd.service systemd-udevd-kernel.socket systemd-udevd-control.socket systemd-udev-trigger.service
# Already set, so that demo.sh changes nothing here. A change also reaches the shared kernel and can move the clock of all containers.
RUN ln -sf /usr/share/zoneinfo/Asia/Kuala_Lumpur /etc/localtime && echo Asia/Kuala_Lumpur > /etc/timezone
COPY machine.sh /usr/local/sbin/kaipay-demo-machine
COPY kaipay-demo-machine.service /etc/systemd/system/
RUN sed -i 's/\r$//' /usr/local/sbin/kaipay-demo-machine /etc/systemd/system/kaipay-demo-machine.service \
  && chmod 755 /usr/local/sbin/kaipay-demo-machine && systemctl enable kaipay-demo-machine
STOPSIGNAL SIGRTMIN+3
CMD ["/sbin/init"]
