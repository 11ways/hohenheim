# Node 20 workspace/application runtime, for the Alchemy sites the Merlina migration carries
# (Skerit.com, Shortlinker, Scaffold, the Blackblock website: 20.8 to 20.19). See
# ../README.md for the contract every runtime image keeps (tini PID 1, /home/site, numeric
# uid, /bin/bash).
FROM node:20-bookworm-slim AS node

FROM ubuntu:22.04

# The base, the package list and the reasons for both are ../node-18/Dockerfile's: these
# sites' node_modules were built on Ubuntu 22.04 and are copied, so the image is Ubuntu 22.04
# with the libraries their native modules link. A library these sites need goes into
# node-18, node-20 and node-24 alike.
# exiv2: alchemy-media runs the `exiv2` COMMAND (`exiv2 -pt`) on every image upload; the library is not it.
RUN apt-get update \
 && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
        bash busybox ca-certificates iproute2 util-linux curl git tini \
        xz-utils python3 make g++ graphicsmagick imagemagick webp libexiv2-27 exiv2 \
        libcairo2 libpango-1.0-0 libpangocairo-1.0-0 librsvg2-2 libjpeg-turbo8 libgif7 \
        libx11-6 libxext6 libxi6 libgl1 libgl1-mesa-dri libglx-mesa0 libegl1 xvfb \
        fontconfig fonts-dejavu-core \
 && rm -rf /var/lib/apt/lists/*

COPY --from=node /usr/local/ /usr/local/
COPY --from=node /opt/ /opt/

# The Incus lane's PID 1 (see ../hohenheim-init): shared by every runtime image and
# copied into each build context by RuntimeImages.materializeContext.
COPY hohenheim-init /sbin/hohenheim-init
COPY hohenheim-dhcp /sbin/hohenheim-dhcp
RUN chmod 0755 /sbin/hohenheim-init /sbin/hohenheim-dhcp

RUN mkdir -p /home/site && chmod 0777 /home/site

ENV HOME=/home/site \
    NPM_CONFIG_CACHE=/home/site/.npm \
    DISPLAY=:99 \
    PATH=/home/site/node_modules/.bin:$PATH

WORKDIR /home/site

ENTRYPOINT ["/usr/bin/tini", "--"]
CMD ["bash", "-lc", "node --version && sleep infinity"]
