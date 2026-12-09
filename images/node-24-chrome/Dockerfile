# Node 24 with a Chrome and Ghostscript, for an app that prints pages to PDF itself (the
# old Arcana: playwright-core drives /usr/bin/chromium, and its PDFs pass through gs). See
# ../README.md for the contract every runtime image keeps (tini PID 1, /home/site, numeric
# uid, /bin/bash).
FROM node:24-bookworm-slim AS node

FROM ubuntu:22.04

# Its own image and not part of node-24: the browser alone is several hundred MB, which
# every other Node 24 app would carry for nothing.
# The base, the first five package lines and the reasons for both are ../node-18/Dockerfile's
# (the old Arcana loads canvas, exiv2 and mmmagic compiled on Ubuntu 22.04).
# exiv2: alchemy-media runs the `exiv2` COMMAND (`exiv2 -pt`) on every image upload; the library is not it.
# unzip: the browser download is a zip. ghostscript: gs.
# libnss3 .. libdrm2: the libraries Chrome links (the list its own packaging depends on).
# fonts-liberation: the metric twins of the fonts most documents name, so a printed page
# keeps its line breaks. fonts-dejavu, fonts-noto-color-emoji: the rest of what its PDFs draw.
RUN apt-get update \
 && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
        bash busybox ca-certificates iproute2 util-linux curl git tini \
        xz-utils python3 make g++ graphicsmagick imagemagick webp libexiv2-27 exiv2 \
        libcairo2 libpango-1.0-0 libpangocairo-1.0-0 librsvg2-2 libjpeg-turbo8 libgif7 \
        libx11-6 libxext6 libxi6 libgl1 libgl1-mesa-dri libglx-mesa0 libegl1 xvfb \
        fontconfig fonts-dejavu-core \
        unzip ghostscript \
        libnss3 libnspr4 libdbus-1-3 libatk1.0-0 libatk-bridge2.0-0 libcups2 libxkbcommon0 libatspi2.0-0 \
        libxcomposite1 libxdamage1 libxfixes3 libxrandr2 libgbm1 libasound2 libdrm2 \
        fonts-liberation fonts-dejavu fonts-noto-color-emoji \
 && rm -rf /var/lib/apt/lists/*

COPY --from=node /usr/local/ /usr/local/
COPY --from=node /opt/ /opt/

# AIDEV-NOTE: Ubuntu 22.04 packages no Chromium (chromium-browser is a stub for a snap, which
# no container runs), so the browser is Chrome for Testing, which its makers publish per
# version for exactly this use. Both versions are pinned so that the image a host builds
# next month is the image built today; a newer browser is a new image tag.
RUN npx --yes @puppeteer/browsers@3.3.1 install chrome@158.0.8127.107 --path /opt/chrome \
 && ln -s /opt/chrome/chrome/linux-158.0.8127.107/chrome-linux64/chrome /usr/bin/chromium \
 && rm -rf /root/.npm \
 && /usr/bin/chromium --version

# The Incus lane's PID 1 (see ../hohenheim-init): shared by every runtime image and
# copied into each build context by RuntimeImages.materializeContext.
COPY hohenheim-init /sbin/hohenheim-init
COPY hohenheim-dhcp /sbin/hohenheim-dhcp
RUN chmod 0755 /sbin/hohenheim-init /sbin/hohenheim-dhcp

RUN mkdir -p /home/site && chmod 0777 /home/site

ENV HOME=/home/site \
    NPM_CONFIG_CACHE=/home/site/.npm \
    DISPLAY=:99 \
    PUPPETEER_EXECUTABLE_PATH=/usr/bin/chromium \
    PATH=/home/site/node_modules/.bin:$PATH

WORKDIR /home/site

ENTRYPOINT ["/usr/bin/tini", "--"]
CMD ["bash", "-lc", "node --version && sleep infinity"]
