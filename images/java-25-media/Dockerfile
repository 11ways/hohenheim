# Java 25 with Sketerm's headless browser and the media programs, for a Zenit app that
# reads, tags and converts audio (Ampcove). java-25-browsing's recipe plus ffmpeg, fpcalc
# (libchromaprint-tools) and Python with venv. See ../README.md for the contract every
# runtime image keeps (tini PID 1, /home/site, numeric uid, /bin/bash).
FROM eclipse-temurin:25-jdk-noble

# Every package up to the fonts is java-25-browsing's; see its Dockerfile for why each is there.
# ffmpeg, libchromaprint-tools: decoding and fingerprinting audio. python3-venv is needed at
# RUN time: the app makes its own virtual environment under /home/site and installs into it
# with pip, as any uid, never into the system's Python. unzip: archives the app unpacks.
# libatomic1: libatomic.so.1, which PyTorch's ROCm build loads on import (Ampcove's analysis, 2026-12-17); nothing of
# PyTorch itself is in the image, the app installs it into its own environment.
# fluidsynth, timgm6mb-soundfont: a MIDI or karaoke file made sound (Ampcove, 2026-12-25), with the 6 MB General MIDI
# bank at /usr/share/sounds/sf2/TimGM6mb.sf2.
# AIDEV-NOTE: no bubblewrap. Jelle ruled against a nested sandbox inside an app
# (RULINGS 2026-12-16 01:30); untrusted decoding, if ever, goes through Hohenheim's sandbox API.
RUN apt-get update \
 && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
        bash busybox ca-certificates iproute2 util-linux curl git tini \
        libcurl4t64 libnss3 libnspr4 libdbus-1-3 libatk1.0-0t64 libatk-bridge2.0-0t64 libatspi2.0-0t64 \
        libxkbcommon0 libxcomposite1 libxdamage1 libxfixes3 libxrandr2 libxext6 libx11-6 libxcb1 \
        libgbm1 libdrm2 libasound2t64 libcups2t64 libpango-1.0-0 libcairo2 libexpat1 libglib2.0-0t64 \
        fontconfig fonts-dejavu-core fonts-liberation fonts-noto-color-emoji \
        ffmpeg libchromaprint-tools python3 python3-venv python3-pip unzip libatomic1 \
        fluidsynth timgm6mb-soundfont \
 && rm -rf /var/lib/apt/lists/*

# Sketerm exactly as java-25-browsing pins it (version and hash): a newer one is a new tag of both.
ARG SKETERM_VERSION=0.2.6
ARG SKETERM_SHA256=ae1e628aa4411c30cf37a369a6f3d29f5f9ac132ca76a07f5a63c157d14f6451
RUN curl -fsSL -o /tmp/sketerm.tar.gz \
        "https://github.com/skerit/sketerm/releases/download/v${SKETERM_VERSION}/sketerm-headless-${SKETERM_VERSION}-linux-x86_64.tar.gz" \
 && echo "${SKETERM_SHA256}  /tmp/sketerm.tar.gz" | sha256sum -c - \
 && tar -xzf /tmp/sketerm.tar.gz -C /opt \
 && rm /tmp/sketerm.tar.gz \
 && ln -s /opt/sketerm/bin/sketerm-mcp /usr/local/bin/sketerm \
 && (ldd /opt/sketerm/cef/libcef.so | grep 'not found' && exit 1 || true) \
 && (ldd /opt/sketerm/bin/sketerm-webengine | grep 'not found' && exit 1 || true)

# The build fails here when a media program or a library the app's Python packages load is missing or cannot start.
RUN ffmpeg -hide_banner -version >/dev/null && fpcalc -version >/dev/null && python3 -m venv --help >/dev/null \
 && ldconfig -p | grep -q 'libatomic\.so\.1 ' \
 && fluidsynth --version >/dev/null && test -s /usr/share/sounds/sf2/TimGM6mb.sf2

# The Incus lane's PID 1 (see ../hohenheim-init): shared by every runtime image and
# copied into each build context by RuntimeImages.materializeContext.
COPY hohenheim-init /sbin/hohenheim-init
COPY hohenheim-dhcp /sbin/hohenheim-dhcp
RUN chmod 0755 /sbin/hohenheim-init /sbin/hohenheim-dhcp

RUN mkdir -p /home/site && chmod 0777 /home/site

ENV HOME=/home/site \
    GRADLE_USER_HOME=/home/site/.gradle \
    MAVEN_OPTS=-Duser.home=/home/site

WORKDIR /home/site

ENTRYPOINT ["/usr/bin/tini", "--"]
CMD ["bash", "-lc", "java -version && sleep infinity"]
