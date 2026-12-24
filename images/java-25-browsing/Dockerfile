# Java 25 with Sketerm's headless browser, for a Zenit app that prints PDFs or drives web
# pages (zenit-browsing runs `sketerm mcp`). See ../README.md for the contract every runtime
# image keeps (tini PID 1, /home/site, numeric uid, /bin/bash).
FROM eclipse-temurin:25-jdk-noble

# Its own image and not part of java-25: the browser alone is several hundred MB, which
# every other Java 25 app would carry for nothing.
# The first line is java-25's. libcurl4t64 .. libglib2.0-0t64: the libraries Sketerm's
# server and its browser engine (CEF) link; the ldd step below fails the build on a miss.
# fonts-liberation: the metric twins of the fonts most documents name, so a printed page
# keeps its line breaks. fonts-dejavu-core, fonts-noto-color-emoji: the rest of what a PDF draws.
RUN apt-get update \
 && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
        bash busybox ca-certificates iproute2 util-linux curl git tini \
        libcurl4t64 libnss3 libnspr4 libdbus-1-3 libatk1.0-0t64 libatk-bridge2.0-0t64 libatspi2.0-0t64 \
        libxkbcommon0 libxcomposite1 libxdamage1 libxfixes3 libxrandr2 libxext6 libx11-6 libxcb1 \
        libgbm1 libdrm2 libasound2t64 libcups2t64 libpango-1.0-0 libcairo2 libexpat1 libglib2.0-0t64 \
        fontconfig fonts-dejavu-core fonts-liberation fonts-noto-color-emoji \
 && rm -rf /var/lib/apt/lists/*

# AIDEV-NOTE: Sketerm is taken as its published headless bundle and never compiled here: a
# host builds this context itself, without a cache, once per recipe (RuntimeImageBuilds), and
# the compile downloads about 4 GB. Version and hash are pinned so that the image a host builds
# next month is the image built today; a newer Sketerm is a new image tag.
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
