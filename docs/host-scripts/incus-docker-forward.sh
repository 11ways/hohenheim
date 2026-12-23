#!/bin/bash
# Docker sets the IPv4 FORWARD policy to DROP, which silently blackholes forwarded
# traffic for Incus bridges (IPv6 is unaffected because Docker does not manage it).
# DOCKER-USER is evaluated before Docker's own rules, so allow the Incus bridges there.
#
# WILDCARDS, not an enumeration: hhx-<token> extra-NIC bridges are created and
# deleted at RUNTIME (one per hohenheim controller), so any boot-time list goes
# stale the moment a new controller deploys -- and the failure it produces is the
# half-masked kind (IPv4 blackholed, IPv6 fine). iptables' trailing '+' matches
# any interface name with that prefix, so one boot-time rule covers every bridge
# that will ever exist.
#
# LAN bridges (install-host.sh --lan-bridge, the Proxmox vmbr0 shape) are named in
# /etc/default/incus-docker-forward as LAN_BRIDGES="hhlan0 ...": with br_netfilter
# loaded (Docker loads it) traffic between a guest's port and the uplink of such a
# bridge passes FORWARD too, so a guest and the LAN reach each other only with these.
#
# Idempotent: -C checks before inserting.
#
# Install: /usr/local/sbin/incus-docker-forward.sh, run by the oneshot
# incus-docker-forward.service (After=docker.service incus.service,
# PartOf=docker.service, WantedBy=multi-user.target docker.service); install-host.sh
# installs both from the jar (hohenheim-host/incus-docker-forward.sh) with --incus-pool or --lan-bridge.
set -u
LAN_BRIDGES=""
if [ -r /etc/default/incus-docker-forward ]; then
    . /etc/default/incus-docker-forward
fi
for br in 'incusbr+' 'hhx-+' 'hohenheim-extra' $LAN_BRIDGES; do
    for cmd in iptables ip6tables; do
        $cmd -C DOCKER-USER -i "$br" -j ACCEPT 2>/dev/null || $cmd -I DOCKER-USER -i "$br" -j ACCEPT
        $cmd -C DOCKER-USER -o "$br" -j ACCEPT 2>/dev/null || $cmd -I DOCKER-USER -o "$br" -j ACCEPT
    done
done
exit 0
