# The TeX environment for the manual's PDF (scripts/manual.sh --tex-container): Ubuntu 24.04's TeX Live,
# the packages of apt-packages.txt and nothing else. Built and pushed by scripts/manual-tex-image.sh;
# its tag is a hash of this file and apt-packages.txt, so a change to either makes a new image.
# Build context: docs/manual.
FROM ubuntu:24.04@sha256:168a88cc61bdd95c8f871e3903d4e0a525e340c2b28a70dadd6d1503ecc7c391

LABEL org.opencontainers.image.source="https://github.com/Egernet-CS/agern"
LABEL org.opencontainers.image.description="TeX Live (Ubuntu 24.04 packages) for building the Agern manual's PDF"

COPY apt-packages.txt /tmp/apt-packages.txt

# Mirrors fail now and then: retry, and do not hang on a dead connection.
RUN printf '%s\n' 'Acquire::Retries "5";' 'Acquire::http::Timeout "30";' 'Acquire::https::Timeout "30";' \
        >/etc/apt/apt.conf.d/99agern-retries \
    && apt-get update \
    && xargs -a /tmp/apt-packages.txt env DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
    && rm -rf /var/lib/apt/lists/* /tmp/apt-packages.txt
