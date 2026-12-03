#!/bin/sh
# SPDX-License-Identifier: Apache-2.0
# Replaces the database `green` with a copy of `blue`, as the operations guide describes for a clone.
# Production promotes a read replica instead; the dump and restore here only stand in for it.
set -eu
export PGHOST=postgres PGUSER=keycloak
echo "Cloning the database blue into green …"
psql -d postgres -v ON_ERROR_STOP=1 -c "DROP DATABASE IF EXISTS green WITH (FORCE)" -c "CREATE DATABASE green"
pg_dump -Fc blue | pg_restore -d green --no-owner --exit-on-error
# Without this, GREEN finds BLUE's nodes in the copied discovery table and may join their Infinispan cluster.
psql -d green -v ON_ERROR_STOP=1 -c "DELETE FROM jgroups_ping" -c "DELETE FROM server_config WHERE server_config_key = 'crt_jgroups'"
echo "Done; start GREEN with: docker compose --profile green up -d --build kc-green"
