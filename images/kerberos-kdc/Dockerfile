# MIT Kerberos (krb5kdc and kadmind) from Debian's own packages, for the "Kerberos KDC" starter template
# (KerberosKdc). See ../README.md for the contract.
#
# The base is pinned by digest (debian:trixie-slim) and the packages by the day of Debian's archive they come from
# (snapshot.debian.org, 2026-12-06: krb5 1.21.3-5+deb13u2, read on Daystrom 2026-12-07), so every server builds this
# image from the same userland, today and later. The image's tag is a hash of this context (KerberosKdc.reference),
# so an edit here is a new image every server builds at the app's next start.
#
# AIDEV-NOTE: never pin a package version against deb.debian.org: Debian's mirrors keep only a suite's current
# version (trixie's point release and trixie-security's), so a pinned version stops installing the day a newer
# security update lands (seen 2026-12-07: krb5-kdc=1.21.3-5+deb13u1, still trixie's own, no longer installs beside
# deb13u2's libraries). The snapshot of a day never changes and never goes. To take Debian's newer updates, move
# SNAPSHOT to a later day; Check-Valid-Until is off for the snapshot's own sources only (deb822, nothing left in
# apt.conf), because a snapshot's Release files expire, as the node-10 and node-12 images' archive.debian.org sources
# do, and the archive keyring in the base image still signs them.
FROM debian@sha256:8aa5a7bf5a1955bddbe7d74fcdd0b91ab30e74362a8b73af672b0481b35b44a0

ARG SNAPSHOT=20261206T000000Z

RUN rm -f /etc/apt/sources.list /etc/apt/sources.list.d/* \
 && printf 'Types: deb\nURIs: http://snapshot.debian.org/archive/debian/%s\nSuites: trixie trixie-updates\nComponents: main\nSigned-By: /usr/share/keyrings/debian-archive-keyring.gpg\nCheck-Valid-Until: no\n\nTypes: deb\nURIs: http://snapshot.debian.org/archive/debian-security/%s\nSuites: trixie-security\nComponents: main\nSigned-By: /usr/share/keyrings/debian-archive-keyring.gpg\nCheck-Valid-Until: no\n' \
      "$SNAPSHOT" "$SNAPSHOT" > /etc/apt/sources.list.d/debian.sources \
 && apt-get -o Acquire::Retries=3 update \
 && DEBIAN_FRONTEND=noninteractive apt-get -o Acquire::Retries=3 install -y --no-install-recommends bash ca-certificates tini \
      krb5-kdc krb5-admin-server krb5-user \
 && rm -rf /var/lib/apt/lists/* \
 && rm -f /etc/krb5kdc/kdc.conf

# The daemons run as this user; the launcher alone runs as root, to read the delivered key and hand files over.
RUN groupadd --system --gid 750 krb5kdc \
 && useradd --system --uid 750 --gid 750 --home-dir /var/lib/krb5kdc --no-create-home --shell /usr/sbin/nologin krb5kdc \
 && mkdir -p /etc/krb5kdc /var/lib/krb5kdc /run/secrets /run/hohenheim-kdc \
 && chown krb5kdc:krb5kdc /etc/krb5kdc /var/lib/krb5kdc /run/hohenheim-kdc \
 && chmod 0700 /etc/krb5kdc /run/hohenheim-kdc

# The Incus lane's PID 1 (see ../hohenheim-init): shared by every runtime image and
# copied into each build context by RuntimeImages.materializeContext.
COPY hohenheim-init /sbin/hohenheim-init
COPY hohenheim-dhcp /sbin/hohenheim-dhcp
COPY hohenheim-kdc /usr/local/sbin/hohenheim-kdc
RUN chmod 0755 /sbin/hohenheim-init /sbin/hohenheim-dhcp /usr/local/sbin/hohenheim-kdc

RUN mkdir -p /home/site && chmod 0777 /home/site

ENV HOME=/home/site

WORKDIR /home/site

ENTRYPOINT ["/usr/bin/tini", "--"]
CMD ["/usr/local/sbin/hohenheim-kdc"]
