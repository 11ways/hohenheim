# Node 24 with a Chromium and Ghostscript, for an app that prints pages to PDF itself (the
# old Arcana: playwright-core drives /usr/bin/chromium, and its PDFs pass through gs). See
# ../README.md for the contract every runtime image keeps (tini PID 1, /home/site, numeric
# uid, /bin/bash).
FROM node:24-bookworm-slim

# Its own image and not part of node-24: Chromium alone is several hundred MB, which every
# other Node 24 app would carry for nothing.
# The first two package lines and their reasons are ../node-18/Dockerfile's.
# chromium: the browser at /usr/bin/chromium. fonts-liberation: the metric twins of the
# fonts most documents name, so a printed page keeps its line breaks. ghostscript: gs.
RUN apt-get update \
 && apt-get install -y --no-install-recommends bash busybox ca-certificates iproute2 util-linux curl git tini \
        xz-utils python3 make g++ graphicsmagick imagemagick webp libexiv2-27 \
        libx11-6 libxext6 libxi6 libgl1 libgl1-mesa-dri libglx-mesa0 libegl1 xvfb \
        fontconfig fonts-dejavu-core \
        chromium fonts-liberation ghostscript \
 && rm -rf /var/lib/apt/lists/*

# The Incus lane's PID 1 (see ../hohenheim-init): shared by every runtime image and
# copied into each build context by RuntimeImages.materializeContext.
COPY hohenheim-init /sbin/hohenheim-init
COPY hohenheim-dhcp /sbin/hohenheim-dhcp
RUN chmod 0755 /sbin/hohenheim-init /sbin/hohenheim-dhcp

RUN mkdir -p /home/site && chmod 0777 /home/site

ENV HOME=/home/site \
    NPM_CONFIG_CACHE=/home/site/.npm \
    PUPPETEER_EXECUTABLE_PATH=/usr/bin/chromium \
    PATH=/home/site/node_modules/.bin:$PATH

WORKDIR /home/site

ENTRYPOINT ["/usr/bin/tini", "--"]
CMD ["bash", "-lc", "node --version && sleep infinity"]
