# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only

# CloudBridge Hub image, built on the host that runs it (docs/install/hub-docker.md). linux/arm64 verified natively.
# The image builds for linux/amd64, with every dependency installed from hash-pinned wheels. Under QEMU emulation 647
# of 653 hub tests pass; the other 6 are latency benchmarks and tests bound to the connector heartbeat window, which
# the roughly 15x slower emulation exceeds. amd64 has not yet been verified on native hardware; CI runs a non-blocking
# native amd64 job.
# Base pinned by digest: the multi-arch OCI index of python:3.12-slim (amd64 and arm64 included), 2026-11-25.
FROM python:3.12-slim@sha256:191083cdf6c7bda8c76158983163ead5d5cf7b77cf3033e805bb0f5296f51b4b

ARG UID=1000
ARG GID=1000

ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1 \
    PIP_NO_CACHE_DIR=1 \
    PIP_DISABLE_PIP_VERSION_CHECK=1 \
    OTEL_SDK_DISABLED=true \
    CB_DATA_DIR=/data \
    CB_IN_CONTAINER=1 \
    CB_BIND_HOST=0.0.0.0
# CB_BIND_HOST=0.0.0.0 is the container's own network namespace: exposure is decided by the host publish address
# (compose publishes one LAN address only). Outside a container `serve` refuses wildcard binds.

RUN groupadd --gid ${GID} cloudbridge \
 && useradd --uid ${UID} --gid ${GID} --no-create-home --home-dir /nonexistent --shell /usr/sbin/nologin cloudbridge

WORKDIR /app
COPY requirements.txt .
# Hash-verified, no dependency resolution; `pip check` proves every transitive dependency is pinned and present.
RUN pip install --require-hashes --no-deps --only-binary=:all: -r requirements.txt && pip check

COPY cloudbridge_hub ./cloudbridge_hub
ENV PYTHONPATH=/app
RUN printf '#!/bin/sh\nexec python -m cloudbridge_hub.cli "$@"\n' > /usr/local/bin/cloudbridge-hub \
 && chmod 0755 /usr/local/bin/cloudbridge-hub \
 && python -m compileall -q /app/cloudbridge_hub \
 && chown -R root:root /app && chmod -R u=rwX,go=rX /app

# TLS material, the database and all files live in the /data volume, never in the image.
RUN mkdir -p /data && chown ${UID}:${GID} /data && chmod 0700 /data
VOLUME ["/data"]

USER ${UID}:${GID}
EXPOSE 8640

HEALTHCHECK --interval=30s --timeout=5s --start-period=20s --retries=3 \
  CMD python -c "import os,ssl,urllib.request;c=ssl.create_default_context(cafile='/data/tls/ca.pem');urllib.request.urlopen('https://127.0.0.1:%s/healthz'%os.environ.get('CB_PORT','8640'),context=c,timeout=4).read()" || exit 1

ENTRYPOINT ["cloudbridge-hub"]
CMD ["serve"]
