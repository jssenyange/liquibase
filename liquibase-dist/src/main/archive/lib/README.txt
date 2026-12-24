## Global Library Directory

This directory contains the global library files managed by the end user. Jar files in this directory are automatically added to all Liquibase CLI runs.
Any jar files you would like to include in only certain projects can be added to a `liquibase_libs` directory in your current working directory.

The libraries which ship with Liquibase can be found in the `LIQUIBASE_HOME/internal/lib` directory.

The JDBC drivers for SQL Server (`mssql-jdbc.jar`), MySQL (`mysql-connector-j.jar`) and PostgreSQL (`postgresql.jar`) are here already.
To use another version, replace the file.
