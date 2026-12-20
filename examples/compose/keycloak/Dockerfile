# SPDX-License-Identifier: Apache-2.0
# One Keycloak image per cluster: the build argument KEYCLOAK_VERSION chooses the version, CLUSTER the theme's colour.
# The build context is the repository root, or the root of the distribution ZIP, so the extension's JAR is
# switchyard-spi/target/switchyard-spi-*.jar in a checkout and switchyard-spi-*.jar in the ZIP (see Dockerfile.dockerignore).
ARG KEYCLOAK_VERSION

FROM registry.access.redhat.com/ubi9/ubi-minimal AS extension
# chooses the extension's JAR by version when the build directory holds several, such as one left from a release build
ARG SWITCHYARD_VERSION
COPY . /in/
RUN jars="$(ls /in/switchyard-spi/target/switchyard-spi-${SWITCHYARD_VERSION:-*}.jar /in/switchyard-spi-${SWITCHYARD_VERSION:-*}.jar 2>/dev/null | grep -v -e -sources -e -javadoc || true)"; \
    if [ -z "$jars" ]; then \
      echo "ERROR: no switchyard-spi-${SWITCHYARD_VERSION:-*}.jar found. In a checkout, build the extension first: ./mvnw -B -pl switchyard-spi,switchyard-proxy -am package -DskipTests" >&2; \
      exit 1; \
    fi; \
    if [ "$(echo "$jars" | wc -l)" -ne 1 ]; then \
      echo "ERROR: several extension JARs found, remove all but one or set the build argument SWITCHYARD_VERSION:" $jars >&2; \
      exit 1; \
    fi; \
    cp "$jars" /switchyard-spi.jar

FROM quay.io/keycloak/keycloak:${KEYCLOAK_VERSION}
ARG CLUSTER=blue
ARG TRACING_ENABLED=false
ARG TRACING_EXPORTER=cdi
COPY --from=extension /switchyard-spi.jar /opt/keycloak/providers/
COPY examples/compose/providers/ /opt/keycloak/providers/
COPY examples/compose/keycloak/theme/account/theme.properties /opt/keycloak/themes/switchyard/account/theme.properties
COPY examples/compose/keycloak/theme/account/resources/${CLUSTER}.svg /opt/keycloak/themes/switchyard/account/resources/switchyard-cluster.svg
RUN QUARKUS_OTEL_TRACES_EXPORTER=${TRACING_EXPORTER} /opt/keycloak/bin/kc.sh build --db=postgres --health-enabled=true --metrics-enabled=true --tracing-enabled=${TRACING_ENABLED}
