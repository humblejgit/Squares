#!/bin/sh
set -eu
export SQUARES_PASSWORD="$(cat /run/secrets/api_db)"
export IDENTITY_PASSWORD="$(cat /run/secrets/identity_db)"
test -n "$SQUARES_PASSWORD" && test -n "$IDENTITY_PASSWORD" || exit 1
psql -v ON_ERROR_STOP=1 --username "$POSTGRES_USER" --dbname postgres <<'SQL'
\getenv squares_password SQUARES_PASSWORD
\getenv identity_password IDENTITY_PASSWORD
CREATE ROLE squares LOGIN PASSWORD :'squares_password';
CREATE ROLE identity_app LOGIN PASSWORD :'identity_password';
CREATE DATABASE squares OWNER squares;
CREATE DATABASE identity_db OWNER identity_app;
REVOKE ALL ON DATABASE squares FROM PUBLIC;
REVOKE ALL ON DATABASE identity_db FROM PUBLIC;
REVOKE CONNECT ON DATABASE postgres FROM PUBLIC;
SQL
