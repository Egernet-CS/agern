# The build environment of a release: public images by digest (the index of all platforms), the same for CI and for the
# control build of whoever signs. scripts/control-build.sh reads the two lines from the commit it builds and uses the
# images as they are: nothing builds this file. It is a Dockerfile so that Dependabot keeps it current; tag and digest
# change together.

# Builds the web frontend, and downloads what the build needs.
FROM docker.io/library/node:24.24.0-bookworm-slim@sha256:57701ab7c5e907b8a28c043c4ae5dad66156fc2016bc05602f07d688cf2c0202 AS node
# Builds agern.jar.
FROM docker.io/library/eclipse-temurin:17.0.21.1_2-jdk-noble@sha256:e1023fefc4dc08fe5d48911edd23a43534c131cd06565857761a6485c59066c4 AS jdk
