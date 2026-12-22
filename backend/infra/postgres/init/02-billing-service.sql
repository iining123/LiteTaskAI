\set ON_ERROR_STOP on
\getenv billing_user BILLING_DATABASE_USER
\getenv billing_password BILLING_DATABASE_PASSWORD
\if :{?billing_user}
\else
  \set billing_user litetask_billing
\endif
\if :{?billing_password}
\else
  \set billing_password litetask_billing_dev_password
\endif

SELECT format('CREATE ROLE %I LOGIN PASSWORD %L', :'billing_user', :'billing_password')
WHERE NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = :'billing_user')
\gexec
SELECT format('CREATE DATABASE litetask_billing OWNER %I', :'billing_user')
WHERE NOT EXISTS (SELECT 1 FROM pg_database WHERE datname = 'litetask_billing')
\gexec
REVOKE ALL ON DATABASE litetask_billing FROM PUBLIC;
SELECT format('GRANT CONNECT, TEMPORARY ON DATABASE litetask_billing TO %I', :'billing_user')
\gexec
