#!/bin/sh
# Configures OpenLDAP with the administrator password from the environment, loads the seed LDIF and runs slapd in the foreground (D-120).
set -eu
cat > /etc/openldap/slapd.conf <<CONF
include /etc/openldap/schema/core.schema
include /etc/openldap/schema/cosine.schema
include /etc/openldap/schema/inetorgperson.schema
modulepath /usr/lib/openldap
moduleload back_mdb.so
pidfile /run/openldap/slapd.pid
database mdb
maxsize 104857600
suffix "$LDAP_BASE"
rootdn "$LDAP_ADMIN"
rootpw $LDAP_ADMIN_PASSWORD
directory /var/lib/openldap/openldap-data
index objectClass eq
index uid eq
CONF
chmod 600 /etc/openldap/slapd.conf
mkdir -p /run/openldap /var/lib/openldap/openldap-data
slapadd -f /etc/openldap/slapd.conf -l /seed/seed.ldif
# stats logging prints "slapd starting", which the environment waits for, and one line per operation
exec slapd -f /etc/openldap/slapd.conf -h ldap:/// -d stats
