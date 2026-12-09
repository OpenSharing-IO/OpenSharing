-- type is narrowed so the alias key fits MySQL's 3072-byte index limit, and kept the same on
-- every database.
alter table os_shared_data_objects alter column type set data type varchar(32);
alter table os_shared_data_objects alter column shared_as_table rename to shared_as_name;
alter table os_shared_data_objects drop constraint uk_shared_objects_alias;
alter table os_shared_data_objects add constraint uk_shared_objects_alias
    unique (share_id, type, shared_as_schema, shared_as_name);
alter table os_shared_data_objects drop constraint uk_shared_objects_source;
alter table os_shared_data_objects add constraint uk_shared_objects_source
    unique (share_id, type, full_name);
