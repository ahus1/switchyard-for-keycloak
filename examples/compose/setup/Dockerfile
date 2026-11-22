# SPDX-License-Identifier: Apache-2.0
# The helper container of the Compose example: it creates the certificates and the secrets with openssl.
FROM registry.access.redhat.com/ubi9/ubi-minimal
RUN microdnf install -y --setopt=install_weak_deps=0 --nodocs openssl && microdnf clean all
COPY setup.sh /usr/local/bin/setup.sh
ENTRYPOINT ["/usr/local/bin/setup.sh"]
