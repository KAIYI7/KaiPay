#!/bin/sh
# KaiPay owns its database, but is no superuser.
set -eu
psql -v ON_ERROR_STOP=1 -v password="$(cat /run/secrets/DB_PASSWORD)" <<'SQL'
CREATE ROLE kaipay LOGIN PASSWORD :'password';
CREATE DATABASE kaipay OWNER kaipay;
SQL
