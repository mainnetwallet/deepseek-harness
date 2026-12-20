# Linux userland that runs inside the Android app (under proot).
# Built for linux/arm64 in CI; the build context is android/build/rootfs-work (see scripts/build-rootfs.sh).
FROM --platform=linux/arm64 node:24-bookworm-slim

ENV DEBIAN_FRONTEND=noninteractive

# Tools the agent's shell commands commonly need.
RUN apt-get update \
 && apt-get install -y --no-install-recommends \
      bash ca-certificates curl git jq less make nano openssh-client procps python3 ripgrep unzip xz-utils zip \
 && rm -rf /var/lib/apt/lists/* /var/cache/apt/* \
 && rm -rf /usr/share/doc /usr/share/man /usr/share/info /usr/share/locale /usr/local/include \
 && rm -rf /usr/local/lib/node_modules/npm/docs /usr/local/lib/node_modules/npm/man

# dsh was installed for linux/arm64 on the CI host (pure JS plus prebuilt natives) and is copied in as-is.
COPY stage/node_modules /opt/dsh/node_modules
RUN printf '#!/bin/sh\nexec node /opt/dsh/node_modules/@deepseek-ai/dsh/lib/bin.js "$@"\n' > /usr/local/bin/dsh \
 && chmod 755 /usr/local/bin/dsh \
 && mkdir -p /root/workspace
