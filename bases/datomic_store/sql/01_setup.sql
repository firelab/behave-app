DROP DATABASE IF EXISTS datomic;
DROP ROLE IF EXISTS datomic;

-- Run with the password as a psql variable, never written here:
--   psql -U postgres -v password="$DATOMIC_SQL_PASSWORD" -f 01_setup.sql
CREATE ROLE datomic LOGIN PASSWORD :'password';

CREATE DATABASE datomic
 WITH OWNER = datomic
      TEMPLATE template0
      ENCODING = 'UTF8'
      TABLESPACE = pg_default
      LC_COLLATE = 'en_US.UTF-8'
      LC_CTYPE = 'en_US.UTF-8'
      CONNECTION LIMIT = -1;
