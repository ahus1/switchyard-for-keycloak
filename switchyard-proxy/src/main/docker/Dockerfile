# SPDX-License-Identifier: Apache-2.0
# The only image definition of the proxy (D-143); its build context is switchyard-proxy/target/image/.
ARG BASE_IMAGE=registry.access.redhat.com/hi/openjdk:21-runtime
FROM ${BASE_IMAGE}

# The base image names Red Hat as name, vendor and maintainer, which a derived image must not claim
LABEL name="switchyard-for-keycloak-proxy" \
      vendor="Switchyard for Keycloak" \
      maintainer="Switchyard for Keycloak" \
      org.opencontainers.image.vendor="Switchyard for Keycloak" \
      org.opencontainers.image.title="Switchyard for Keycloak proxy" \
      org.opencontainers.image.description="Switchyard upgrades Keycloak without downtime; the proxy routes traffic and carries changes between the clusters." \
      org.opencontainers.image.licenses="Apache-2.0" \
      org.opencontainers.image.source="https://github.com/ahus1/switchyard-for-keycloak" \
      org.opencontainers.image.url="https://github.com/ahus1/switchyard-for-keycloak"

COPY LICENSE.txt NOTICE THIRD-PARTY.txt /licenses/
COPY switchyard-proxy.jar /opt/switchyard/switchyard-proxy.jar
# The base image has no shell, so the state and spill directories come from the build context, owned by the image's user
COPY --chown=65532:0 data/ /home/build/data/
COPY --chown=65532:0 spill/ /home/build/spill/
ENV SWITCHYARD_STATE_DIRECTORY=/home/build/data \
    SWITCHYARD_QUEUE_SPILL_DIRECTORY=/home/build/spill

ENTRYPOINT ["java", "-jar", "/opt/switchyard/switchyard-proxy.jar"]
