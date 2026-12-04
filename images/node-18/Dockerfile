# Node 18 workspace/application runtime, for the Alchemy sites the Merlina migration carries
# (Vlaams Oogfonds, Eleven Ways, Rincemaft, Sheska docs: 18.12). See ../README.md for the
# contract every runtime image keeps (tini PID 1, /home/site, numeric uid, /bin/bash).
FROM node:18-bookworm-slim

# These sites' node_modules were built on Ubuntu 22.04 (glibc 2.35) and are copied, never
# reinstalled (private and withdrawn dependencies), so the base must carry glibc 2.35 or
# newer and the libraries their native modules link: bookworm does (glibc 2.36).
# python3/make/g++: node-gyp, so an npm install with a native module that ships no
# prebuilt binary (measured 2026-08-29: alchemymvc's @picturae/mmmagic) builds
# instead of failing -- a Node runtime that cannot install native modules is not one.
# graphicsmagick/imagemagick/webp: alchemy-media shells out to gm, convert and cwebp for
# every image derivative (see ../node-16/Dockerfile for how each absence shows).
# libexiv2-27: @11ways/exiv2 links libexiv2.so.27, which bookworm carries.
# libx11-6/libxext6/libxi6/libgl1/libgl1-mesa-dri/libglx-mesa0/libegl1/xvfb: the canvas and
# gl modules link the X and GL libraries, and a site that renders with gl starts Xvfb.
# fontconfig/fonts-dejavu-core: text drawn on a canvas needs one real font.
# The same list as ../node-20 and ../node-24: a library these sites need goes into all three.
RUN apt-get update \
 && apt-get install -y --no-install-recommends bash busybox ca-certificates iproute2 util-linux curl git tini \
        xz-utils python3 make g++ graphicsmagick imagemagick webp libexiv2-27 \
        libx11-6 libxext6 libxi6 libgl1 libgl1-mesa-dri libglx-mesa0 libegl1 xvfb \
        fontconfig fonts-dejavu-core \
 && rm -rf /var/lib/apt/lists/*

# The Incus lane's PID 1 (see ../hohenheim-init): shared by every runtime image and
# copied into each build context by RuntimeImages.materializeContext.
COPY hohenheim-init /sbin/hohenheim-init
COPY hohenheim-dhcp /sbin/hohenheim-dhcp
RUN chmod 0755 /sbin/hohenheim-init /sbin/hohenheim-dhcp

RUN mkdir -p /home/site && chmod 0777 /home/site

ENV HOME=/home/site \
    NPM_CONFIG_CACHE=/home/site/.npm \
    PATH=/home/site/node_modules/.bin:$PATH

WORKDIR /home/site

ENTRYPOINT ["/usr/bin/tini", "--"]
CMD ["bash", "-lc", "node --version && sleep infinity"]
