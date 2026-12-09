# Node 18 workspace/application runtime, for the Alchemy sites the Merlina migration carries
# (Vlaams Oogfonds, Eleven Ways, Rincemaft, Sheska docs: 18.12). See ../README.md for the
# contract every runtime image keeps (tini PID 1, /home/site, numeric uid, /bin/bash).
# Node itself is the official build, taken from the official image: Ubuntu packages no Node 18.
FROM node:18-bookworm-slim AS node

FROM ubuntu:22.04

# AIDEV-NOTE: Ubuntu 22.04 and not Debian, because these sites' node_modules were built on
# Ubuntu 22.04 and are copied, never reinstalled (private and withdrawn dependencies): a
# module compiled there links Ubuntu's sonames. Measured 2026-12-04 on Vlaams Oogfonds:
# canvas.node needs libjpeg.so.8 (Ubuntu's libjpeg-turbo8), and Debian ships libjpeg.so.62
# only, so on a Debian base no package list makes canvas load.
# python3/make/g++: node-gyp, so an npm install with a native module that ships no
# prebuilt binary (measured 2026-08-29: alchemymvc's @picturae/mmmagic) builds
# instead of failing -- a Node runtime that cannot install native modules is not one.
# graphicsmagick/imagemagick/webp: alchemy-media shells out to gm, convert and cwebp for
# every image derivative (see ../node-16/Dockerfile for how each absence shows).
# libexiv2-27: @11ways/exiv2 links libexiv2.so.27.
# exiv2: alchemy-media runs the `exiv2` COMMAND (`exiv2 -pt`) on every image upload; the library is not it.
# libcairo2/libpango-1.0-0/libpangocairo-1.0-0/librsvg2-2/libjpeg-turbo8/libgif7: what
# canvas links; named here although imagemagick happens to pull most of them in.
# libx11-6/libxext6/libxi6/libgl1/libgl1-mesa-dri/libglx-mesa0/libegl1/xvfb: the gl module
# links the X and GL libraries, and a site that renders with gl starts Xvfb.
# fontconfig/fonts-dejavu-core: text drawn on a canvas needs one real font.
# The same list as ../node-20 and ../node-24: a library these sites need goes into all three.
RUN apt-get update \
 && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
        bash busybox ca-certificates iproute2 util-linux curl git tini \
        xz-utils python3 make g++ graphicsmagick imagemagick webp libexiv2-27 exiv2 \
        libcairo2 libpango-1.0-0 libpangocairo-1.0-0 librsvg2-2 libjpeg-turbo8 libgif7 \
        libx11-6 libxext6 libxi6 libgl1 libgl1-mesa-dri libglx-mesa0 libegl1 xvfb \
        fontconfig fonts-dejavu-core \
 && rm -rf /var/lib/apt/lists/*

# node, npm and corepack live under /usr/local; yarn under /opt, linked from /usr/local/bin.
COPY --from=node /usr/local/ /usr/local/
COPY --from=node /opt/ /opt/

# The Incus lane's PID 1 (see ../hohenheim-init): shared by every runtime image and
# copied into each build context by RuntimeImages.materializeContext.
COPY hohenheim-init /sbin/hohenheim-init
COPY hohenheim-dhcp /sbin/hohenheim-dhcp
RUN chmod 0755 /sbin/hohenheim-init /sbin/hohenheim-dhcp

RUN mkdir -p /home/site && chmod 0777 /home/site

# DISPLAY: where a site that renders with gl starts its Xvfb, and where gl looks for it.
ENV HOME=/home/site \
    NPM_CONFIG_CACHE=/home/site/.npm \
    DISPLAY=:99 \
    PATH=/home/site/node_modules/.bin:$PATH

WORKDIR /home/site

ENTRYPOINT ["/usr/bin/tini", "--"]
CMD ["bash", "-lc", "node --version && sleep infinity"]
