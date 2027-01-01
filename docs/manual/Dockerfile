# The TeX environment for the manual's PDF (scripts/manual.sh --tex-container): Ubuntu 24.04's TeX Live,
# the packages of apt-packages.txt and nothing else. Built and pushed by scripts/manual-tex-image.sh;
# its tag is a hash of this file and apt-packages.txt, so a change to either makes a new image.
# Build context: docs/manual.
FROM ubuntu:24.10@sha256:cdf755952ed117f6126ff4e65810bf93767d4c38f5c7185b50ec1f1078b464cc

LABEL org.opencontainers.image.source="https://github.com/Egernet-CS/agern"
LABEL org.opencontainers.image.description="TeX Live (Ubuntu 24.04 packages) for building the Agern manual's PDF"

COPY apt-packages.txt /tmp/apt-packages.txt

# Mirrors fail now and then: retry, and do not hang on a dead connection.
RUN printf '%s\n' 'Acquire::Retries "5";' 'Acquire::http::Timeout "30";' 'Acquire::https::Timeout "30";' \
        >/etc/apt/apt.conf.d/99agern-retries \
    && apt-get update \
    && xargs -a /tmp/apt-packages.txt env DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
    && rm -rf /var/lib/apt/lists/* /tmp/apt-packages.txt
