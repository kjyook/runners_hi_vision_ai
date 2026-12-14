-- Account IDs follow the shared contract and rhv_account.account_id (up to 128 characters).
-- A forward migration preserves existing V2 installations and their Flyway checksums.
ALTER TABLE SPRING_SESSION MODIFY COLUMN PRINCIPAL_NAME VARCHAR(128);
