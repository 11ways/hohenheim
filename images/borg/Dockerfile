# Borg 1.4.5 from upstream, pinned by hash, for Hohenheim's Borg helper (BorgHelper, BorgImage): one container runs
# one Borg command against one repository over ssh and is removed when it ends. See ../README.md for the contract.
#
# The base is pinned by digest (debian:trixie-slim) and its packages by the day of Debian's archive they come from,
# as images/kerberos-kdc does. Borg itself is upstream's own build, not Debian's: Debian 13's 1.4.0 is open to
# CVE-2026-62268, fixed in 1.4.5 (design BG0 2026-12-17, section 2a). The image's tag is a hash of this context
# (BorgImage.reference), so an edit here is a new image every server builds at its next Borg run.
#
# AIDEV-NOTE: the pinned Borg version lives here alone (BORG_VERSION and its two hashes): BorgImage reads nothing of
# it, the tag follows the content. A newer 1.x is a new version and both hashes, never a floating download.
# e2fsprogs brings filefrag alone for hohenheim-written: a machine image's extents, read without reading the file.
FROM debian@sha256:8aa5a7bf5a1955bddbe7d74fcdd0b91ab30e74362a8b73af672b0481b35b44a0

ARG SNAPSHOT=20261206T000000Z
ARG BORG_VERSION=1.4.5
ARG BORG_SHA256_X86_64=b6cba6b5eee19d51fbf4d89c6090dd40647b856755fffe2e26417365536f2c58
ARG BORG_SHA256_AARCH64=579d977d4eafd5761aee51e4a5bd3c52a5533a4391393d465324f675d14d3bd9

RUN rm -f /etc/apt/sources.list /etc/apt/sources.list.d/* \
 && printf 'Types: deb\nURIs: http://snapshot.debian.org/archive/debian/%s\nSuites: trixie trixie-updates\nComponents: main\nSigned-By: /usr/share/keyrings/debian-archive-keyring.gpg\nCheck-Valid-Until: no\n\nTypes: deb\nURIs: http://snapshot.debian.org/archive/debian-security/%s\nSuites: trixie-security\nComponents: main\nSigned-By: /usr/share/keyrings/debian-archive-keyring.gpg\nCheck-Valid-Until: no\n' \
      "$SNAPSHOT" "$SNAPSHOT" > /etc/apt/sources.list.d/debian.sources \
 && apt-get -o Acquire::Retries=3 update \
 && DEBIAN_FRONTEND=noninteractive apt-get -o Acquire::Retries=3 install -y --no-install-recommends \
      ca-certificates curl e2fsprogs openssh-client tini \
 && rm -rf /var/lib/apt/lists/*

# The build fails here when the download is not the pinned one or Borg cannot start.
RUN case "$(uname -m)" in \
      x86_64) file=borg-linux-glibc231-x86_64.tgz; sum="$BORG_SHA256_X86_64" ;; \
      aarch64) file=borg-linux-glibc235-arm64-gh.tgz; sum="$BORG_SHA256_AARCH64" ;; \
      *) echo "no Borg build for $(uname -m)"; exit 1 ;; \
    esac \
 && curl -fsSL -o /tmp/borg.tgz "https://github.com/borgbackup/borg/releases/download/${BORG_VERSION}/${file}" \
 && echo "${sum}  /tmp/borg.tgz" | sha256sum -c - \
 && tar -xzf /tmp/borg.tgz -C /opt \
 && rm /tmp/borg.tgz \
 && ln -s /opt/borg-dir/borg.exe /usr/local/bin/borg \
 && borg --version | grep -q " ${BORG_VERSION}\$"

COPY hohenheim-borg /usr/local/sbin/hohenheim-borg
COPY hohenheim-exact /usr/local/sbin/hohenheim-exact
RUN chmod 0755 /usr/local/sbin/hohenheim-borg /usr/local/sbin/hohenheim-exact \
 && mkdir -p /run/hohenheim-borg /var/lib/hohenheim-borg \
 && chmod 0700 /run/hohenheim-borg /var/lib/hohenheim-borg

ENV HOME=/var/lib/hohenheim-borg \
    BORG_BASE_DIR=/var/lib/hohenheim-borg

ENTRYPOINT ["/usr/bin/tini", "--", "/usr/local/sbin/hohenheim-borg"]
CMD ["--version"]
