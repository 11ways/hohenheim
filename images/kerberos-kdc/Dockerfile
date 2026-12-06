# MIT Kerberos (krb5kdc and kadmind) from Debian's own packages, for the "Kerberos KDC" starter template
# (KerberosKdc). See ../README.md for the contract.
#
# The base is pinned by digest (debian:trixie-slim) and the krb5 packages by version, both read on Daystrom
# 2026-12-06, so every server builds this image from the same userland. The image's tag is a hash of this context
# (KerberosKdc.reference), so an edit here is a new image every server builds at the app's next start.
#
# AIDEV-NOTE: Debian keeps only a point release's newest version on its mirrors: once a newer krb5 security update
# lands, the pinned versions no longer install and this build fails in words until the pins are moved on.
FROM debian@sha256:8aa5a7bf5a1955bddbe7d74fcdd0b91ab30e74362a8b73af672b0481b35b44a0

RUN apt-get update \
 && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends bash ca-certificates tini \
      krb5-kdc=1.21.3-5+deb13u2 krb5-admin-server=1.21.3-5+deb13u2 krb5-user=1.21.3-5+deb13u2 \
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
