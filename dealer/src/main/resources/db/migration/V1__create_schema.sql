-- DEALER's own schema. Its tables come with the features that need them.
-- IF NOT EXISTS: jOOQ's code generation migrates its container with Flyway set to the `dealer` schema, which then
-- creates the schema itself before this script runs. DEALER's Flyway keeps its history in `public`, and leaves the
-- schema to this script.
CREATE SCHEMA IF NOT EXISTS dealer;
